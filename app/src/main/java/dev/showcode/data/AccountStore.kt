package dev.showcode.data

import dev.showcode.core.Slog
import dev.showcode.core.account.AccountState
import dev.showcode.core.account.BoundAccount
import dev.showcode.core.account.Platform
import dev.showcode.core.account.Session
import dev.showcode.security.SecretBox
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * 账号绑定的唯一写入口。
 *
 * 它只做三件事：把 Cookie 加密后落库、把启停/状态改掉、把密文解开交还调用方。
 * 它**不做**同步、不碰 WebView、不判断登录是否有效——那些属于登录页与 SyncEngine。
 */
class AccountStore(
    private val db: ShowCodeDb,
    private val io: CoroutineDispatcher,
    private val onChanged: (List<BoundAccount>) -> Unit,
) {

    /**
     * 一次绑定的结局。加密/落库都可能失败，**不能**让异常穿过登录页的 WebView 回调：
     * 那条线程上抛出去就是整个 App 崩掉。
     */
    sealed interface BindResult {
        data class Ok(val account: BoundAccount) : BindResult

        /** 没写进任何东西：既有账号、既有状态都原样保留，用户可以原地重试。 */
        data object Failed : BindResult
    }

    suspend fun list(): List<BoundAccount> = withContext(io) { db.accounts() }

    /**
     * 绑定或更新一个平台账号。v1 一平台一条：再次登录会覆盖密文，
     * 但保住 `createdAt` 与用户关掉的启用开关——重新登录不该把「我暂时不用它」冲回「开」。
     */
    suspend fun bind(platform: Platform, label: String?, cookie: String): BindResult = withContext(io) {
        val existing = db.accounts().firstOrNull { it.platform == platform }
        val now = System.currentTimeMillis()
        /* Keystore 被系统重置、key 失效时 encrypt 会抛。先在内存里做完整条账号，
           再一次性写库：失败时库里连半行都不会出现。 */
        val secret = try {
            SecretBox.encrypt(cookie)
        } catch (t: Exception) {
            Slog.w(TAG, t) { "encrypt failed" }
            return@withContext BindResult.Failed
        }
        val account = BoundAccount(
            id = platform.id,
            platform = platform,
            label = label?.takeIf { it.isNotBlank() } ?: platform.label,
            secret = secret,
            enabled = existing?.enabled ?: true,
            state = AccountState.ACTIVE,
            createdAt = existing?.createdAt ?: now,
        )
        try {
            db.upsertAccount(account)
            onChanged(db.accounts())
            BindResult.Ok(account)
        } catch (t: Exception) {
            Slog.w(TAG, t) { "upsert failed" }
            BindResult.Failed
        }
    }

    /** 解不开就返回 null；调用方把账号置 BROKEN，而不是在这里抛。 */
    fun cookieOf(account: BoundAccount): String? = SecretBox.decrypt(account.secret)

    /**
     * 订单来源验证通过后，把平台刷新的 Cookie 并回登录时保存的那份。
     *
     * 只允许「合并」不允许「替换」：京东会轮换会话键，也会在多个 host 上补键；
     * 直接用本次读到的集合覆盖会把登录集越写越小。合并后如果连登录判据都不满足，
     * 说明这次只拿到了匿名 Cookie，宁可不动旧密文。
     *
     * @return true = 密文确实更新了。
     */
    suspend fun refreshCookie(account: BoundAccount, refreshed: String): Boolean = withContext(io) {
        val saved = cookieOf(account) ?: return@withContext false
        val merged = Session.mergeRefresh(account.platform, saved, refreshed) ?: return@withContext false
        val secret = try {
            SecretBox.encrypt(merged.header())
        } catch (t: Exception) {
            Slog.w(TAG, t) { "cookie refresh encrypt failed" }
            return@withContext false
        }
        try {
            val updated = db.updateAccountSecret(account.id, account.secret, secret)
            if (updated) Slog.safe(TAG, "cookie refreshed keys=${merged.values.size}")
            updated
        } catch (t: Exception) {
            Slog.w(TAG, t) { "cookie refresh write failed" }
            false
        }
    }

    suspend fun setEnabled(account: BoundAccount, enabled: Boolean) = withContext(io) {
        db.updateAccountEnabled(account.id, enabled)
        onChanged(db.accounts())
    }

    suspend fun markFailure(account: BoundAccount, state: AccountState, result: String, at: Long) = withContext(io) {
        val current = db.accounts().firstOrNull { it.id == account.id && it.enabled } ?: return@withContext
        db.updateAccountState(current.id, state, current.lastSyncAt, result, at, current.lastSyncPartial)
        onChanged(db.accounts())
    }

    suspend fun remove(account: BoundAccount) = withContext(io) {
        db.deleteAccount(account.id)
        onChanged(db.accounts())
    }

    private companion object {
        const val TAG = "AccountStore"
    }
}
