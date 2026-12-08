package dev.showcode.data.fetch

import android.app.Activity
import dev.showcode.core.Parcel
import dev.showcode.core.Slog
import dev.showcode.core.SyncPerf
import dev.showcode.core.Stage
import dev.showcode.core.account.FetchOutcome
import dev.showcode.core.account.FailureKind
import dev.showcode.core.account.FetchedParcel
import dev.showcode.core.account.GoodsInfo
import dev.showcode.core.account.OrderStage
import dev.showcode.core.account.Platform
import dev.showcode.core.account.Session
import dev.showcode.core.account.StageMachine
import dev.showcode.core.account.SyncPhase
import dev.showcode.core.account.SyncProgress
import dev.showcode.core.account.TraceEntry
import dev.showcode.core.account.TraceParser
import dev.showcode.core.account.detailNeeded
import dev.showcode.core.account.fallbackFetchedParcel
import dev.showcode.core.account.goodsPriceText
import dev.showcode.core.account.isBlockedOrderPrompt
import dev.showcode.core.account.isFinishedOrderPrompt
import dev.showcode.core.account.isVirtualGoodsTitle
import dev.showcode.core.account.needsDetailForPrompt
import dev.showcode.core.account.normalizeImageUrl
import dev.showcode.core.account.orderTimeMs
import dev.showcode.core.account.stageOfPrompt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * 淘宝：先用 mtop 拿订单列表，再逐单取 SSR 物流详情（含 mailNo 与多段轨迹）。
 *
 * 这条链路不需要 WebView：签名是 `_m_h5_tk` 的 MD5，接口只读。代价是 mtop 改签/改字段时
 * 会静默返回空——所以失败只影响淘宝这一家，短信/通知/手动导入照旧。
 *
 * ⚠️ 未在真机淘宝账号上验证过（P4 需要用户登录一次）；代码按参考实现的真实字段编写。
 */
object TbFetcher {

    private const val TAG = "TbFetcher"
    private const val APPKEY = "12574478"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; M2102K1C) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/105.0.0.0 Mobile Safari/537.36 EdgA/105.0.1343.48"

    suspend fun fetch(
        activity: Activity?,
        accountId: String,
        cookie: String,
        /** 库里这个账号已有的件（键 = 订单号）。状态没变的单不再进详情页。 */
        known: Map<String, Parcel> = emptyMap(),
        /** 这个账号从没成功同步过：主源空时也值得试一次第二源，否则首装用户永远看不到件。 */
        neverSynced: Boolean = false,
        /** 这一轮走到哪一步：顶栏的「读取详情 2/8」就是它。 */
        onProgress: suspend (SyncProgress) -> Unit = {},
        onCookie: (String) -> Unit = {},
        /** 最终条目里带码的到站件；上层可立即落库，不必等整批。 */
        onParcelReady: suspend (FetchedParcel) -> Unit = {},
        /** 分段耗时；null = 不打点。 */
        perf: SyncPerf? = null,
    ): FetchOutcome =
        withContext(Dispatchers.IO) {
            if (cookie.isBlank()) {
                return@withContext FetchOutcome.Failure("Cookie 为空，需要重新登录", FailureKind.AUTH)
            }
            val activeKnown = known.values.count { !it.retired && !it.picked }
            var currentCookie = cookie
            val saveCookie: (String) -> Unit = { refreshed ->
                currentCookie = Session.mergeRefresh(Platform.TB, currentCookie, refreshed)?.header()
                    ?: currentCookie
                onCookie(currentCookie)
            }
            var listFailure: FetchFailure? = null
            var page: OrderPage? = try {
                listOrders(cookie, saveCookie)
            } catch (f: FetchFailure) {
                Slog.w(TAG, f) { "listOrders failed" }
                listFailure = f
                null
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                Slog.w(TAG, t) { "listOrders failed" }
                null
            }
            /* 主源空/失败时，用 WebView 打开 H5 订单页抓页面自己发出的订单响应。
               这是拼多多同款的第二数据源；它签名、风控参数都由页面生成，不伪造请求。 */
            if (activity != null &&
                (page == null || (page.orders.isEmpty() && (activeKnown > 0 || neverSynced)))
            ) {
                perf?.mark("second_source_start")
                val webOrders = try {
                    TbWebSource.fetchOrders(activity, currentCookie, saveCookie)
                } catch (auth: FetchFailure) {
                    if (page == null) listFailure = auth
                    null
                } catch (t: Throwable) {
                    t.rethrowIfCancellation()
                    Slog.w(TAG, t) { "second source failed" }
                    null
                }
                perf?.mark("second_source_done", extra = "orders=${webOrders?.size ?: 0}")
                if (webOrders != null) {
                    Slog.safe(TAG, "second-source orders=${webOrders.size}")
                    page = OrderPage(webOrders, ended = false)
                }
            }
            val resolved = page ?: return@withContext FetchOutcome.Failure(
                listFailure?.message ?: "订单列表请求失败，稍后再试",
                listFailure?.kind ?: FailureKind.TRANSIENT,
            )
            val detailCookie = currentCookie
            val orders = resolved.orders
            Slog.safe(TAG, "orders=${orders.size} ended=${resolved.ended}")
            perf?.mark("list_ready", extra = "orders=${orders.size} ended=${resolved.ended}")
            /* 覆盖度自检：库里有活跃账号件，这次却一条订单都没读到——更可能是接口改版/被风控，
               不是「件都没了」。按瞬时失败处理，不写空快照、不退休任何已有卡。 */
            if (orders.isEmpty() && activeKnown > 0) {
                Slog.safe(TAG, "empty-list-with-known=$activeKnown treat-as-breakage")
                return@withContext FetchOutcome.Failure("订单列表为空（接口可能改版），本次先保留已有数据")
            }
            /* 数量骤降：老库有 4 件以上、这次读到的订单比活跃件还少——更可能是接口改版/翻页丢失，
               不把这次当完整结果，避免退休还没读到的在途件。 */
            if (activeKnown >= 4 && orders.size < activeKnown) {
                Slog.safe(TAG, "order-count-drop=$activeKnown->${orders.size} treat-as-breakage")
                return@withContext FetchOutcome.Failure("订单数量异常减少（可能接口改版），本次先保留已有数据")
            }
            orders.forEachIndexed { i, o ->
                Slog.i(TAG) {
                    "list[$i] sn=${Slog.mask(o.id)} status=${o.status.ifBlank { "<空>" }} " +
                        "goods=${o.goods?.title?.take(32) ?: "<无>"}"
                }
            }
            /* 状态分布只打计数，不含订单号/商品名；用于现场判断「为什么活跃单数为 0」。
               unrecognized 单列：它是词表补录的入口，不能混在「没有活跃件」里。 */
            Slog.safe(
                TAG,
                "statuses=" + orders.groupingBy { it.status.ifBlank { "<空>" } }.eachCount()
                    .entries.joinToString("|") { "${it.key}:${it.value}" } +
                    " unrecognized=" + orders.count { OrderStage.stageOf(it.status) == null },
            )
            /* 卡券/虚拟商品只有「发货」，没有物流签收：不进详情，也不留在首页。
               列表偶尔不给商品信息，这时用库里同号行记住的标题兜底；老行交给退休。 */
            val virtualIds = orders.filter {
                isVirtualGoodsTitle(it.goods?.title) || isVirtualGoodsTitle(known[it.id]?.goodsTitle)
            }.map { it.id }.toSet()
            /* 取消/关闭/退款/待付款的单不进详情，但要让库里同号的在途卡退休；
               历史单也不再占用详情名额。 */
            val history = orders.filter { closesOrder(it.status) }.map { it.id }
            /* 候选 = 所有「明确没结束、也不是待付款」的单。认不出的状态也要进：
               词表没收录只说明排序靠后，不说明件不存在。 */
            val pending = orders.filter {
                needsDetailForPrompt(it.status) && it.id !in virtualIds
            }.sortedBy { detailRank(it.status) }
            val now = System.currentTimeMillis()
            /* 详情是贵操作：有上限；但**超出上限的候选也要有兜底条目**，不能消失。 */
            val detailTargets = pending
                .filter { detailNeeded(it.id, stageOfPrompt(it.status), known, now) }
                .take(MAX_DETAILS)
            Slog.safe(
                TAG,
                "pending=${pending.size} detailTargets=${detailTargets.size} " +
                    "skip=${pending.size - detailTargets.size} history=${history.size} " +
                    "virtual=${virtualIds.size}",
            )
            /* 详情被门控跳过的老行保持原样；没有老行的（新单/超出详情名额）必须走兜底，
               否则它在首页会静默消失。 */
            val detailIds = detailTargets.map { it.id }.toSet()
            val worklist = pending.filter { it.id in detailIds || known[it.id] == null }
            /* 详情是纯 HTTP、彼此独立：四路并发把多单的等待从「串行累加」压成「几轮」。
               进度按**完成数**报，所以并发下也只增不减。 */
            val done = AtomicInteger()
            perf?.mark("details_start", extra = "targets=${detailTargets.size} pending=${pending.size}")
            val attempts = coroutineScope {
                detailTargets.map { order ->
                    async(detailDispatcher) {
                        val attempt = try {
                            val outcome = detail(detailCookie, accountId, order)
                            val parsed = outcome.parcel
                            if (parsed != null &&
                                parsed.stage == Stage.AT_STATION &&
                                parsed.code.isNotBlank()
                            ) {
                                onParcelReady(parsed)
                            }
                            Attempt(order, outcome)
                        } catch (t: Throwable) {
                            t.rethrowIfCancellation()
                            Attempt(order, DetailOutcome(null, "exception:${t.message}", ""))
                        }
                        val at = done.incrementAndGet()
                        onProgress(SyncProgress(SyncPhase.DETAILS, at, detailTargets.size))
                        perf?.mark("detail_done", extra = "done=$at/${detailTargets.size}")
                        attempt
                    }
                }.awaitAll()
            }
            val byOrder = attempts.associateBy { it.order.id }
            val result = mutableListOf<FetchedParcel>()
            var detailsFailed = 0
            var fallbackCount = 0
            worklist.forEachIndexed { index, order ->
                val outcome = byOrder[order.id]?.outcome
                val parsed = outcome?.parcel
                /* 兜底优先级：详情解析结果 > 列表状态。列表状态认不出来时保留 UNKNOWN，
                   由首页显示「轨迹待补」，绝不让这件从结果里消失。 */
                val item = when {
                    parsed == null -> fallbackOf(accountId, order, now)
                    parsed.stage == Stage.UNKNOWN -> {
                        val stage = OrderStage.stageOf(order.status)
                        if (stage != null && stage != Stage.DONE) parsed.copy(stage = stage, pointName = null) else parsed
                    }
                    else -> parsed
                }
                Slog.i(TAG) {
                    "result[$index] sn=${Slog.mask(order.id)} status=${order.status.ifBlank { "<空>" }} " +
                        "detail=${outcome?.reason?.ifBlank { "ok" } ?: "skipped-budget"} " +
                        "parcel=${parsed != null} fallback=${parsed == null && item != null} " +
                        "stage=${item?.stage ?: "<none>"} goods=${order.goods?.title?.take(28) ?: "<无>"}"
                }
                /* 详情抓取失败但用列表状态兜底：结果照常返回，但计数要如实上报，
                   账号状态行会说「N 件轨迹待补」，不冒充全成功。 */
                if (item != null) {
                    result.add(item)
                    if (parsed == null) fallbackCount++
                } else {
                    detailsFailed++
                }
            }
            /* 只有「所有需要结果的候选都没有任何可用结果」才算整批失败；有兜底时不再误报。 */
            if (worklist.isNotEmpty() && result.isEmpty()) {
                return@withContext FetchOutcome.Failure("${detailsFailed} 件都没有可用信息，稍后再试")
            }
            /* 只在订单接口给出结束信号时才交 seen；只有一页、又说不清是否看全时保持空集。 */
            val seen = if (resolved.ended) orders.map { it.id }.toSet() else emptySet()
            Slog.safe(TAG, "result=${result.size} fallback=$fallbackCount detailsFailed=$detailsFailed")
            FetchOutcome.Success(
                parcels = result,
                historyOrderSns = history,
                seenOrderSns = seen,
                detailsFailed = detailsFailed,
                fallbackCount = fallbackCount,
                retireOrderSns = virtualIds.toList(),
            )
        }

    internal data class Order(val id: String, val status: String, val goods: GoodsInfo? = null)

    /** 订单列表的一页：订单本身，外加「接口有没有明确说没有下一页」。 */
    internal data class OrderPage(val orders: List<Order>, val ended: Boolean)

    private data class DetailOutcome(
        val parcel: FetchedParcel?,
        val reason: String,
        val mailNo: String,
    )

    private data class Attempt(
        val order: Order,
        val outcome: DetailOutcome,
    )

    private const val MAX_DETAILS = 16

    /* 详情页单独收紧超时：16 单 / 4 路，单件最坏 8+10s，整批 ≈ 72s 封顶。
       慢到 18s 还没返回的页下一次同步会重试，不能让它把整轮拖到两分钟。 */
    private const val DETAIL_CONNECT_TIMEOUT_MS = 8_000
    private const val DETAIL_READ_TIMEOUT_MS = 10_000

    /** 详情是独立请求，并发四路；再高只会让 mtop 更容易触发风控。 */
    private const val DETAIL_PARALLELISM = 4
    private val detailDispatcher = Dispatchers.IO.limitedParallelism(DETAIL_PARALLELISM)

    /** SSR 页面正文里的预计送达文案（`logistics` JSON 不含这个字段）。 */
    private val ETA = Regex("预计[^，。；\"\\\\<]{0,18}")

    /**
     * 历史/阻断状态：不进详情，但要让库里同号的在途卡退休。
     * 词表在 core 里，和拼多多/京东共用一套口径，不在这里写死平台名。
     */
    private fun closesOrder(status: String): Boolean =
        isBlockedOrderPrompt(status) || isFinishedOrderPrompt(status)

    /** 真正待取/在途优先；历史单已在候选集合外。 */
    private fun detailRank(status: String): Int = when (OrderStage.stageOf(status)) {
        Stage.AT_STATION -> 0
        Stage.DELIVERING -> 1
        Stage.IN_TRANSIT -> 2
        else -> 3
    }

    /** 详情失败/没名额时的兜底：用列表状态先入列，绝不让活跃单消失。 */
    private fun fallbackOf(accountId: String, order: Order, at: Long): FetchedParcel? =
        fallbackFetchedParcel(
            platform = Platform.TB,
            accountId = accountId,
            orderSn = order.id,
            prompt = order.status,
            goods = order.goods,
            at = at,
        )

    /** 协程取消必须原样抛出，不能被当成「同步失败」。 */
    private fun Throwable.rethrowIfCancellation() {
        if (this is kotlinx.coroutines.CancellationException) throw this
    }

    private const val MAX_LIST_PAGES = 5

    /**
     * 订单列表：最多翻 [MAX_LIST_PAGES] 页，按 orderId 去重合并。
     *
     * 只认接口自己的结束信号；如果接口忽略 page 参数、每页都返回同一批，
     * 这里会因去重得到同一份集合，且 ended 保持 false —— 此时上层不会提交 seen，
     * 不会误退休任何在途件（宁可留一张旧卡，不删一件真件）。
     */
    private fun listOrders(cookie: String, onCookie: (String) -> Unit): OrderPage {
        val merged = LinkedHashMap<String, Order>()
        var currentCookie = cookie
        var ended = false
        for (page in 1..MAX_LIST_PAGES) {
            val one = listOrdersPage(currentCookie, page) { refreshed ->
                currentCookie = refreshed
                onCookie(refreshed)
            }
            one.orders.forEach { merged[it.id] = it }
            ended = one.ended || one.orders.isEmpty()
            if (ended) break
        }
        return OrderPage(merged.values.toList(), ended)
    }

    private fun listOrdersPage(cookie: String, page: Int, onCookie: (String) -> Unit): OrderPage {
        val data = JSONObject()
            .put("tabCode", "all")
            .put("page", page)
            .put("OrderType", "OrderList")
            .put("templateConfigVersion", "0")
            .put("appName", "tborder")
            .put("appVersion", "3.0")
            .put("condition", "{\"version\":\"1.0.0\",\"appChannel\":\"\"}")
            .put("ttid", "201200@taobao_h5_9.18.0")
            .put("requestIdentity", "#t#ip#h5")
            .toString()
        val (body, refreshed) = mtopCall(cookie, "mtop.taobao.order.queryboughtlistv2", "1.0", data)
        Slog.i(TAG) { "boughtlist len=${body.length}" }
        if (body.isBlank()) throw FetchFailure("订单接口返回空响应，稍后再试", FailureKind.TRANSIENT)
        return parseOrderResponse(body).also { onCookie(refreshed) }
    }

    /**
     * 解析订单 JSON（mtop 响应或 WebView 捕获到的页面响应，两种 schema 都认）。
     * 解析失败抛 [FetchFailure]，让上层决定是主源失败还是第二源无数据。
     */
    internal fun parseOrderResponse(body: String): OrderPage {
        val root = runCatching { JSONObject(jsonpBody(body)) }.getOrNull()
            ?: throw FetchFailure("订单接口返回不是 JSON（可能已改版）", FailureKind.TRANSIENT)
        for (code in errorCodes(root)) {
            if (isTaobaoSessionError(code)) {
                throw FetchFailure("登录已失效，需要重新登录", FailureKind.AUTH)
            }
            if (code.startsWith("FAIL_SYS_TOKEN_")) {
                throw FetchFailure("订单接口令牌暂时不可用，稍后再试", FailureKind.TRANSIENT)
            }
        }
        val dataObj = root.optJSONObject("data")
            ?: throw FetchFailure("订单接口返回结构不可识别（可能已改版）", FailureKind.TRANSIENT)
        val inner = runCatching { JSONObject(dataObj.optString("result")) }.getOrNull()
            ?: dataObj.optJSONObject("data")
            ?: throw FetchFailure("订单接口返回结构不可识别（可能已改版）", FailureKind.TRANSIENT)
        val out = mutableListOf<Order>()
        val mainOrders = inner.optJSONArray("mainOrders")
        if (mainOrders != null) {
            for (i in 0 until mainOrders.length()) {
                val o = mainOrders.getJSONObject(i)
                val id = o.optString("id")
                if (id.isBlank()) continue
                val status = o.optJSONObject("statusInfo")?.optString("text").orEmpty()
                out.add(Order(id, status, goodsOf(o)))
            }
            /* 只有接口明确说「没有下一页」才敢把这张单看全。 */
            return OrderPage(out, orderListEnded(inner, out.size))
        }
        val keys = inner.keys()
        var sawMainKey = false
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.startsWith("Main_")) continue
            sawMainKey = true
            val fields = inner.optJSONObject(k)?.optJSONObject("fields") ?: continue
            val id = fields.optString("orderId").ifBlank { k.removePrefix("Main_") }
            if (id.isNotBlank()) out.add(Order(id, fields.optString("orderStatus")))
        }
        if (!sawMainKey) {
            throw FetchFailure("订单接口没有订单列表字段（可能已改版）", FailureKind.TRANSIENT)
        }
        return OrderPage(out, orderListEnded(inner, out.size))
    }

    private fun errorCodes(root: JSONObject): List<String> {
        val codes = root.optJSONArray("ret") ?: return emptyList()
        return List(codes.length()) { codes.optString(it).substringBefore("::").trim().uppercase() }
    }

    private fun tokenOf(cookie: String): String? =
        Session.parse(cookie)["_m_h5_tk"]?.substringBefore('_')?.takeIf { it.isNotBlank() }

    /** 已有令牌就直接读取订单。只有平台明确拒绝令牌时，才使用平台给的新令牌重试一次。 */
    internal fun requestWithMtopToken(
        cookie: String,
        refresh: (String) -> String,
        request: (String, String) -> Pair<String, String>,
    ): Pair<String, String> {
        val initial = if (tokenOf(cookie) == null) refresh(cookie) else cookie
        val token = tokenOf(initial)
            ?: throw FetchFailure("订单接口令牌暂时不可用，稍后再试", FailureKind.TRANSIENT)
        val first = request(initial, token)
        val codes = runCatching { errorCodes(JSONObject(jsonpBody(first.first))) }.getOrDefault(emptyList())
        if (codes.any(::isTaobaoSessionError) || codes.none { it.startsWith("FAIL_SYS_TOKEN_") }) return first

        val updated = if (tokenOf(first.second) != token && tokenOf(first.second) != null) first.second
        else refresh(first.second)
        val nextToken = tokenOf(updated)?.takeIf { it != token } ?: return first
        return request(updated, nextToken)
    }

    private fun detail(cookie: String, accountId: String, order: Order): DetailOutcome {
        val url = "https://pages-g.m.taobao.com/wow/z/app/mtb/logisticsV2/h5-detail" +
            "?x-ssr=true&bizOrderId=${URLEncoder.encode(order.id, "UTF-8")}"
        val (detailCode, html) = httpGet(url, cookie)
        if (detailCode !in 200..299) return DetailOutcome(null, "http-$detailCode", "")
        Slog.i(TAG) { "detail html order=${Slog.mask(order.id)} len=${html.length}" }
        if (html.isBlank()) return DetailOutcome(null, "empty-html", "")
        val logistics = ssrLogistics(html)
        Slog.i(TAG) { "detail logistics order=${Slog.mask(order.id)} found=${logistics != null}" }
        if (logistics == null) return DetailOutcome(null, "no-ssr-logistics", "")
        val company = logistics.optJSONObject("logisticCompany")
            ?: return DetailOutcome(null, "no-logisticCompany", "")
        val mailNo = logistics.optString("mailNo").ifBlank { company.optString("mailNo") }
        Slog.i(TAG) { "detail mailNo=${Slog.mask(mailNo)} company=${company.optString("name")}" }
        /* 「预计明天送达」只出现在 SSR 页面正文里（logistics JSON 没有这个字段）。
           订单列表的 statusInfo 只给「物流运输中」，所以必须从这里读，不能编造。 */
        val eta = ETA.find(html)?.value?.trim().orEmpty()
        Slog.i(TAG) { "detail eta order=${Slog.mask(order.id)} text=${eta.ifBlank { "<无>" }}" }
        if (order.status.contains("待付款") || order.status.contains("退款") ||
            order.status.contains("关闭") || order.status.contains("取消")
        ) return DetailOutcome(null, "closed-status:${order.status}", mailNo)
        val stages = logistics.optJSONArray("multiStage") ?: JSONArray()
        val now = System.currentTimeMillis()
        val traces = buildList {
            for (i in 0 until stages.length()) {
                val st = stages.getJSONObject(i)
                val label = stageText(st).trim()
                val subtitle = st.optString("subtitle").trim()
                val line = listOf(label, subtitle).filter { it.isNotBlank() }.joinToString(" ")
                if (line.isBlank()) continue
                /* 时间能读出来就带上；读不出就留 null，由状态机按单调规则兜底，
                   绝不拿数组顺序当成「最新在前」。 */
                val at = StageMachine.traceTimeMs(st.optString("time"))
                    ?: StageMachine.traceTimeMs(subtitle)
                add(TraceEntry(line, at))
            }
        }
        /* 必要取证：数组顺序、每条原文与时间、订单状态，真机日志里能直接看出是哪一步判错。 */
        Slog.i(TAG) {
            "detail stages order=${Slog.mask(order.id)} status=${order.status} n=${traces.size} " +
                "traces=${traces.joinToString(" | ") { "${it.text.take(28)}@${it.at}" }}"
        }
        val parsed = TraceParser.parseTraces(
            platform = Platform.TB,
            accountId = accountId,
            orderSn = order.id,
            trackingNo = mailNo,
            traces = traces,
            at = now,
            goods = order.goods,
            /* 状态只给订单汇总；预计送达来自 SSR 页面正文，拼在汇总里供首页读，不伪造在轨迹里。
               淘宝订单列表只给「物流运输中」，但用户看到的是「已发货」这一层口径，
               补一个显式词，首页据此显示「已发货」而不是泛化的「运输中」。 */
            status = buildList {
                if (order.status.contains("运输中")) add("已发货")
                if (order.status.isNotBlank()) add(order.status)
                if (eta.isNotBlank()) add(eta)
            }.joinToString(" "),
        )
        Slog.i(TAG) {
            "detail parsed=${parsed != null} stage=${parsed?.stage} explicit=${parsed?.explicitPickup} " +
                "point=${parsed?.pointName} code=${Slog.mask(parsed?.code)}/${parsed?.codeKind} " +
                "textLen=${traces.sumOf { it.text.length }}"
        }
        return DetailOutcome(
            parcel = parsed,
            reason = if (parsed != null) "" else "parser-null(mailNo=${mailNo.ifBlank { "<无>" }})",
            mailNo = mailNo,
        )
    }

    /**
     * mainOrders 里的商品：第一个 subOrder 的 `itemInfo` 给 title / pic；
     * 价格、店铺、下单时间可能挂在 itemInfo、shopInfo、extra、orderInfo 上，逐个候选读。
     * 读不到就留 null——淘宝各版本的字段并不稳定。
     */
    private fun goodsOf(order: JSONObject): GoodsInfo? {
        val item = order.optJSONArray("subOrders")?.optJSONObject(0)?.optJSONObject("itemInfo")
        val title = item?.optString("title")?.trim()?.takeIf { it.isNotEmpty() }
        val image = normalizeImageUrl(item?.optString("pic"))
        val price = goodsPriceText(
            item?.optJSONObject("priceInfo")?.optString("price")
                ?: item?.optString("price")
                ?: order.optJSONObject("payInfo")?.optString("actualFee"),
        )
        val shop = sequenceOf(
            order.optJSONObject("shopInfo")?.optString("shopName"),
            order.optJSONObject("sellerInfo")?.optString("sellerNick"),
            order.optString("shopName"),
            order.optString("sellerNick"),
        ).firstOrNull { !it.isNullOrBlank() }
        val orderedAt = sequenceOf(
            order.optJSONObject("extra")?.opt("createTime"),
            order.optJSONObject("orderInfo")?.opt("createTime"),
            order.opt("createTime"),
            order.optJSONObject("payInfo")?.opt("payTime"),
        ).mapNotNull { orderTimeMs(it) }.firstOrNull()
        if (title == null && image == null && price == null && shop == null && orderedAt == null) return null
        return GoodsInfo(title, image, price, shop, orderedAt)
    }

    private fun ssrLogistics(html: String): JSONObject? {
        val marker = "__ICE_SUSPENSE_LOADER__']['undefined'] = "
        val i = html.indexOf(marker)
        if (i < 0) return null
        return try {
            val obj = JSONTokener(html.substring(i + marker.length)).nextValue() as JSONObject
            val data = obj.optJSONObject("result")?.optJSONObject("data") ?: return null
            data.optJSONObject("newLogistics")?.optJSONObject("fields")
                ?: data.optJSONObject("logisticsDetailH5")?.optJSONObject("fields")
        } catch (e: Throwable) {
            null
        }
    }

    private fun stageText(stage: JSONObject): String {
        val sb = StringBuilder()
        val ld = stage.optJSONObject("labelDesc")
        if (ld != null) {
            val rich = ld.optJSONArray("richContent")
            if (rich != null) {
                for (r in 0 until rich.length()) sb.append(rich.optJSONObject(r)?.optString("text") ?: "")
            } else {
                sb.append(ld.optString("text"))
            }
        }
        if (sb.isEmpty()) sb.append(stage.optString("text"))
        return sb.toString()
    }

    private fun mtopCall(cookie: String, api: String, version: String, dataRaw: String): Pair<String, String> {
        val base = "https://h5api.m.taobao.com/h5/$api/$version/"
        val headers = mapOf(
            "User-Agent" to UA,
            "Origin" to "https://h5.m.taobao.com",
            "Referer" to "https://h5.m.taobao.com/",
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Cookie" to cookie,
        )
        return requestWithMtopToken(
            cookie = cookie,
            refresh = { current ->
                val (code, _, setCookies) = httpRequest("$base?appKey=$APPKEY", headers + ("Cookie" to current))
                if (code !in 200..299) throw FetchFailure("订单接口 HTTP $code", httpFailureKind(code))
                updateTaobaoCookie(current, setCookies)
            },
        ) { current, token ->
            val t = System.currentTimeMillis().toString()
            val sign = md5("$token&$t&$APPKEY&$dataRaw")
            val url = base + "?jsv=2.3.18&appKey=$APPKEY&t=$t&sign=$sign" +
                "&type=jsonp&dataType=jsonp&data=" + URLEncoder.encode(dataRaw, "UTF-8")
            val (code, responseBody, setCookies) = httpRequest(url, headers + ("Cookie" to current))
            if (code !in 200..299) throw FetchFailure("订单接口 HTTP $code", httpFailureKind(code))
            responseBody to updateTaobaoCookie(current, setCookies)
        }
    }

    private fun httpGet(url: String, cookie: String): Pair<Int, String> =
        httpRequest(
            url,
            mapOf("User-Agent" to UA, "Cookie" to cookie),
            connectTimeoutMs = DETAIL_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DETAIL_READ_TIMEOUT_MS,
        ).let { it.first to it.second }

    private fun httpRequest(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int = 12_000,
        readTimeoutMs: Int = 15_000,
    ): Triple<Int, String, List<String>> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val setCookies = if (conn.url.host == URL(url).host) {
                conn.headerFields.entries.firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }
                    ?.value.orEmpty()
            } else {
                emptyList()
            }
            return Triple(code, body, setCookies)
        } finally {
            conn.disconnect()
        }
    }

    private fun jsonpBody(body: String): String {
        val start = body.indexOf('(')
        val end = body.lastIndexOf(')')
        return if (start in 0 until end) body.substring(start + 1, end) else body
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
}

/**
 * 抓取内部用来携带「失败类别」的异常：HTTP 状态码、接口错误形状这些证据
 * 到这里已经判完，上层只需要原样落到 [FetchOutcome.Failure] 上。
 */
internal class FetchFailure(
    message: String,
    val kind: FailureKind,
) : Exception(message)
