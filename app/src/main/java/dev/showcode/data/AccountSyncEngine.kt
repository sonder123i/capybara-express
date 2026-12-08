package dev.showcode.data

import android.app.Activity
import dev.showcode.core.Slog
import dev.showcode.core.SyncPerf
import dev.showcode.core.account.AccountState
import dev.showcode.core.account.BoundAccount
import dev.showcode.core.account.FetchOutcome
import dev.showcode.core.account.FailureKind
import dev.showcode.core.account.FetchedParcel
import dev.showcode.core.account.Platform
import dev.showcode.core.account.SYNC_OK_PREFIX
import dev.showcode.core.account.SyncProgress
import dev.showcode.data.fetch.JdFetcher
import dev.showcode.data.fetch.PddFetcher
import dev.showcode.data.fetch.TbFetcher
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * 账号同步的唯一编排点：解密 → 抓取 → 合并 → 写库 → 记状态。
 *
 * 它刻意不判断「这件该不该显示」——那在 core 的 planAccountSync 与 groupByPoint 里。
 * 它也不做重试/轮询：一次用户动作 = 一次同步；失败就把话说清楚，不在后台偷偷重来。
 */
object AccountSyncEngine {

    private const val TAG = "AccountSyncEngine"

    /**
     * 编排本身放在 IO：解密 Keystore、读写账号表、合并写库都是阻塞调用，
     * 不该占主线程。抓取器自己会切回 Main（WebView 只能主线程），
     * 取消语义不变——[withContext] 可取消，用户离开登录页时整条链一起停。
     */
    suspend fun sync(
        activity: Activity?,
        repository: ParcelRepository,
        account: BoundAccount,
        /** true = 忽略「状态没变就跳过详情」，把这一次当全量重抓。 */
        force: Boolean = false,
        /** 同步走到哪一步；调用方负责切回主线程再改 UI 状态。 */
        onProgress: suspend (SyncProgress) -> Unit = {},
        /** 分段耗时；null = 不打点。 */
        perf: SyncPerf? = null,
    ): AccountSyncResult? = withContext(Dispatchers.IO) {
        try {
            repository.setSyncingAccount(account.id)
            syncOnIo(activity, repository, account, force, onProgress, perf)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Slog.w(TAG, error) { "account sync could not finish" }
            repository.accounts.markFailure(account, account.state, "这次没同步上，稍后再试", System.currentTimeMillis())
            null
        } finally {
            withContext(NonCancellable) { repository.setSyncingAccount(null) }
        }
    }

    private suspend fun syncOnIo(
        activity: Activity?,
        repository: ParcelRepository,
        account: BoundAccount,
        force: Boolean,
        onProgress: suspend (SyncProgress) -> Unit,
        perf: SyncPerf?,
    ): AccountSyncResult? {
        if (!account.enabled) return null
        if (activity == null) {
            repository.accounts.markFailure(account, account.state, "需要在 App 前台才能同步", System.currentTimeMillis())
            return null
        }
        val cookie = repository.accounts.cookieOf(account)
        if (cookie == null) {
            repository.accounts.markFailure(account, AccountState.BROKEN, "凭据解不开，需要重新登录", System.currentTimeMillis())
            return null
        }
        /* 拼多多即使强制同步也需要已知运单来复核列表状态不明的旧到站件。 */
        val knownByOrder = if (force && account.platform != Platform.PDD) {
            emptyMap()
        } else {
            repository.parcelsForAccountSync(account.id)
                .filter { !it.orderSn.isNullOrBlank() }
                .groupBy { it.orderSn.orEmpty() }
        }
        val known = knownByOrder.mapNotNull { (order, parcels) -> parcels.singleOrNull()?.let { order to it } }.toMap()
        perf?.mark("known_ready", account.platform.id, "known=${known.size}")
        /* 列表阶段先报出去：用户至少知道这 20 秒不是在等一个死界面。 */
        onProgress(SyncProgress.Orders)
        perf?.mark("fetch_start", account.platform.id)
        /* 提前落库：详情一产出带码的到站件就写，不等整批。
           同一件靠 key 去重；真实写了才计入 early，整批应用时按 key 排除。 */
        val early = EarlyWrites()
        val onParcelReady: suspend (FetchedParcel) -> Unit = { item ->
            early.accept(repository, account.id, item, perf, account.platform.id)
        }
        /* 只接收已读到订单数据的官方会话，避免登录页或验证页覆盖凭据。 */
        val refreshedCookie = AtomicReference<String?>(null)
        val outcome = when (account.platform) {
            Platform.PDD -> PddFetcher.fetch(
                activity = activity,
                accountId = account.id,
                cookie = cookie,
                known = known,
                knownByOrder = knownByOrder,
                force = force,
                onProgress = onProgress,
                onCookie = { refreshedCookie.set(it) },
                onParcelReady = onParcelReady,
                perf = perf,
            )
            Platform.TB -> TbFetcher.fetch(
                activity = activity,
                accountId = account.id,
                cookie = cookie,
                known = known,
                neverSynced = account.lastSyncAt == null,
                onProgress = onProgress,
                onCookie = { refreshedCookie.set(it) },
                onParcelReady = onParcelReady,
                perf = perf,
            )
            Platform.JD -> JdFetcher.fetch(
                activity = activity,
                accountId = account.id,
                cookie = cookie,
                known = known,
                onProgress = onProgress,
                onCookie = { refreshedCookie.set(it) },
                onParcelReady = onParcelReady,
                perf = perf,
            )
        }
        refreshedCookie.get()?.let { repository.accounts.refreshCookie(account, it) }
        perf?.mark("fetch_done", account.platform.id)
        val at = System.currentTimeMillis()
        when (val decision = decideSync(outcome)) {
            is SyncDecision.Failed -> {
                /* 失败落到账号状态上，并且**不**推进 last_sync_at（mark 不传 at 就是保留旧值）：
                   首页的「很久没同步」判据只认真成功过的章。
                   瞬时失败不改账号既有的状态（原来是 EXPIRED 就还是 EXPIRED，不能因为一次断网
                   把「需要重新登录」擦成 ACTIVE）；只记一次退避时间，别每次回前台都重试。 */
                val state = if (decision.retryable) account.state else decision.state
                val baseMessage = if (account.platform == Platform.PDD && !decision.retryable) {
                    "拼多多登录已失效，请用扫码重新登录（手机号登录会互踢）"
                } else {
                    decision.message
                }
                /* 失败也要如实说：码已经先上屏了，不能让它看起来「什么都没发生」。 */
                val message = if (early.count > 0) {
                    "$baseMessage（码已先更新 ${early.count} 件）"
                } else {
                    baseMessage
                }
                repository.accounts.markFailure(account, state, message, at)
                perf?.mark("failed", account.platform.id, "retryable=${decision.retryable} early=${early.count}")
                /* release 只留错误码与平台标识；原因文案属于业务信息，只在 debug 打。 */
                Slog.failure(TAG, if (decision.retryable) "TRANSIENT" else "AUTH", account.platform.id)
                Slog.i(TAG) { "failure reason=${decision.message}" }
                return null
            }
            is SyncDecision.Succeeded -> {
                perf?.mark("apply_start", account.platform.id, "parcels=${decision.parcels.size}")
                /* 提前写过的件不再进整批：同一件写两次会把「新增 1」记成「新增 1 · 更新 1」，
                   也会让整批的规划拿它自己刚写的行做一次无意义匹配。 */
                val appliedEarly = early.appliedKeys()
                val remaining = decision.parcels.filterNot { earlyKeyOf(it) in appliedEarly }
                val activeOrders = decision.parcels.filter { it.stage != dev.showcode.core.Stage.DONE }
                    .mapNotNull { it.orderSn }.toSet()
                /* 退休与合并放在 repository 的同一个事务里：
                   历史卡片 + 上次进来、这次两处接口都不再返回的残留在途行都在这里处理。
                   空 seenOrderSns 说明这次抓取不完整，宁可留着也不误删（由 repository 判断）。 */
                val result = repository.applyAccountSync(
                    items = remaining,
                    at = at,
                    accountId = account.id,
                    historyOrderSns = decision.historyOrderSns.filterNot { it in activeOrders },
                    seenOrderSns = decision.seenOrderSns,
                    retireOrderSns = decision.retireOrderSns.filterNot { it in activeOrders },
                    earlyAdded = early.added,
                    earlyUpdated = early.updatedCount,
                    detailsFailed = decision.detailsFailed,
                    fallbackCount = decision.fallbackCount,
                ) ?: return null
                perf?.mark(
                    "apply_done",
                    account.platform.id,
                    "remaining=${remaining.size} early=${early.count} " +
                        "added=${result.added} updated=${result.updated}",
                )
                return result
            }
        }
    }
}

/**
 * 三种抓取结局到账号状态的唯一映射。抽成纯函数，单测才能在没有 WebView/DB 的情况下
 * 断言「失败绝不置 ACTIVE」。
 */
sealed interface SyncDecision {
    /** 失败：置非 ACTIVE，且**不**推进 last_sync_at（[advanceLastSyncAt] 恒为 false）。 */
    data class Failed(
        val state: AccountState,
        val message: String,
        /** true = 断网/超时/结构异常，账号保持原状态，稍后重试即可。 */
        val retryable: Boolean = false,
        val advanceLastSyncAt: Boolean = false,
    ) : SyncDecision

    /** 成功（含「成功但零新增」）：可以推进 last_sync_at。 */
    data class Succeeded(
        val parcels: List<dev.showcode.core.account.FetchedParcel>,
        val historyOrderSns: List<String> = emptyList(),
        /** 本次实际见到的订单号；空集时不做残留轨迹退休（抓取可能不完整）。 */
        val seenOrderSns: Set<String> = emptySet(),
        /** 单件详情没抓到的数量；0 = 全部解析成功。 */
        val detailsFailed: Int = 0,
        /** 用列表状态兜底的件数（轨迹待补）。 */
        val fallbackCount: Int = 0,
        /** 确认不是包裹的订单号（卡券/虚拟商品）：退休旧卡，不计入跳过统计。 */
        val retireOrderSns: List<String> = emptyList(),
        val advanceLastSyncAt: Boolean = true,
    ) : SyncDecision
}

/**
 * 抓取结局 → 账号状态。
 *
 * 只有证据指向登录失效（[FailureKind.AUTH]：订单来源要求登录、返回 401 或明确会话失效）
 * 才置 `EXPIRED`。断网、超时、5xx、页面结构异常都归可重试：账号保持原状态，
 * 文案是「这次没同步上，稍后再试」，而不是催人重新登录。
 */
internal fun decideSync(outcome: FetchOutcome): SyncDecision = when (outcome) {
    is FetchOutcome.Failure -> if (outcome.kind == FailureKind.AUTH) {
        SyncDecision.Failed(
            state = AccountState.EXPIRED,
            message = "登录已失效，需要重新登录",
        )
    } else {
        /* 瞬时失败原本只剩「没同步上」四个字，看不出卡在页面超时、脚本没起来、接口改版
           还是详情全没抓到——用户不知道等一等有没有用，排查也只能干瞪眼。
           这里把抓取侧那句短原因归到一个**白名单类别**再上屏：只做关键词归类，
           绝不把原始 reason 直接带出去（「抓取中断」那类可能夹着 URL / 单号）。 */
        val category = transientReasonCategory(outcome.reason)
        SyncDecision.Failed(
            state = AccountState.ACTIVE,
            message = if (category != null) {
                "这次没同步上：$category，稍后再试"
            } else {
                "这次没同步上，稍后再试"
            },
            retryable = true,
        )
    }
    is FetchOutcome.Success -> SyncDecision.Succeeded(
        parcels = outcome.parcels,
        historyOrderSns = outcome.historyOrderSns,
        seenOrderSns = outcome.seenOrderSns,
        detailsFailed = outcome.detailsFailed,
        fallbackCount = outcome.fallbackCount,
        retireOrderSns = outcome.retireOrderSns,
    )
}

/**
 * 成功但零新增也必须说成「成功·没有新件」，不能和失败共用一句话。
 * 跳过要带原因：不然平台说有 3 件、首页只多 1 张卡时，用户无从判断是哪一步漏了。
 *
 * ⚠️ 成功的结果**一定**以 [SYNC_OK_PREFIX] 开头：`last_sync_result` 这一列没有单独的
 * 布尔位，同步轨道就是靠这个前缀区分「上次是成功」还是「上次是失败」。改文案时别丢它。
 */
internal fun syncSuccessMessage(result: AccountSyncResult): String {
    val skipped = result.skippedHistory +
        result.skippedNoTracking + result.skippedNoPoint + result.skippedNoCode
    if (result.added == 0 && result.updated == 0 && skipped == 0 &&
        result.detailsFailed == 0 && result.fallbackCount == 0
    ) {
        return "$SYNC_OK_PREFIX · 没有新件"
    }
    return buildString {
        append(SYNC_OK_PREFIX)
        append(" · 新增 ${result.added} · 更新 ${result.updated}")
        if (skipped > 0) {
            append(" · 跳过 $skipped（")
            val reasons = buildList {
                val history = result.skippedHistory
                if (history > 0) add("已签收 $history")
                if (result.skippedNoTracking > 0) add("无运单号 ${result.skippedNoTracking}")
                if (result.skippedNoPoint > 0) add("无取件点 ${result.skippedNoPoint}")
                if (result.skippedNoCode > 0) add("无取件码 ${result.skippedNoCode}")
            }
            append(reasons.joinToString(" / "))
            append("）")
        }
        /* 中性陈述，不是告警：已解析到的件照常入库，只是这几条没读到。 */
        if (result.detailsFailed > 0) {
            append(" · ${result.detailsFailed} 件详情没抓到")
        }
        if (result.fallbackCount > 0) {
            append(" · ${result.fallbackCount} 件轨迹待补")
        }
    }
}

/**
 * 把抓取失败的原因归类成一句可上屏的短标签。
 * 只按关键词匹配我们自己的文案，任何未识别的原因一律返回 null（退回通用措辞），
 * 这样异常 message 里可能夹带的 URL / 单号永远不会被写进账号卡。
 */
internal fun transientReasonCategory(reason: String): String? {
    val r = reason.trim()
    if (r.isBlank()) return null
    return when {
        r.contains("超时") -> "页面加载超时"
        r.contains("window.name") || r.contains("脚本没有响应") || r.contains("脚本注入") -> "页面脚本没响应"
        r.contains("改版") || r.contains("没有返回数据") -> "订单接口没返回，可能已改版"
        r.contains("跳到了其它页面") -> "订单页被重定向"
        /* 京东/淘宝写「N 件都没有可用信息」，PDD 写「N 件详情都没抓到」。
           只认这几种自有文案，别把异常 message 里可能夹带的 URL / 单号带出去。 */
        (r.contains("详情") && r.contains("没抓")) ||
            r.contains("没有可用信息") ||
            r.contains("件都没有可用") -> "详情页没抓到"
        else -> null
    }
}

/**
 * 提前落库的记账。key 只用于同一次同步内部去重，不落库。
 *
 * 只有真实写了（INSERTED/UPDATED）的 key 会被整批应用排除；
 * SKIPPED（已取/无身份）与 FAILED（撞约束/异常）放回整批，让既有的
 * 规划与计数逻辑照常处理——不在这里另造一套跳过语义。
 */
private class EarlyWrites {
    private val keys = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val inserted = AtomicInteger()
    private val updated = AtomicInteger()
    private val firstMarked = AtomicBoolean()

    val added: Int get() = inserted.get()
    val updatedCount: Int get() = updated.get()
    val count: Int get() = added + updatedCount

    fun appliedKeys(): Set<String> = synchronized(keys) { keys.toSet() }

    suspend fun accept(
        repository: ParcelRepository,
        accountId: String,
        item: FetchedParcel,
        perf: SyncPerf?,
        platform: String,
    ) {
        val key = earlyKeyOf(item) ?: return
        if (!keys.add(key)) return
        val verdict = try {
            repository.applyFetchedNow(accountId, item, System.currentTimeMillis())
        } catch (cancel: CancellationException) {
            keys.remove(key)
            throw cancel
        } catch (t: Throwable) {
            Slog.w("AccountSyncEngine", t) { "early-write failed" }
            EarlyWrite.FAILED
        }
        when (verdict) {
            EarlyWrite.INSERTED -> inserted.incrementAndGet()
            EarlyWrite.UPDATED -> updated.incrementAndGet()
            EarlyWrite.SKIPPED, EarlyWrite.FAILED -> keys.remove(key)
        }
        if ((verdict == EarlyWrite.INSERTED || verdict == EarlyWrite.UPDATED) &&
            firstMarked.compareAndSet(false, true)
        ) {
            perf?.mark("first_code_persisted", platform, "early=$count")
        }
    }
}

/** 提前写的去重键：订单号优先，退回运单号；两者都没有就不提前写。 */
internal fun earlyKeyOf(item: FetchedParcel): String? = when {
    item.trackingNo.isNotBlank() -> "tracking:${item.trackingNo}"
    !item.orderSn.isNullOrBlank() -> "order:${item.accountId}:${item.orderSn}"
    else -> null
}
