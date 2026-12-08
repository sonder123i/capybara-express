package dev.showcode.data

import dev.showcode.core.account.AccountState
import dev.showcode.core.account.BoundAccount
import dev.showcode.core.account.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 前台静默同步的判据。四条红线：
 * 1. 15 分钟节流只认「成功过的章」；
 * 2. 每个账号各看自己的成功与失败时间；
 * 3. 演示 / 无账号 / 已有同步 / 无网络都不跑；
 * 4. BROKEN（和用户停用的）账号不从自动流程里绕过去。
 */
class AutoSyncTest {

    private fun account(
        id: String = "pdd",
        state: AccountState = AccountState.ACTIVE,
        enabled: Boolean = true,
        lastSyncAt: Long? = null,
        lastFailureAt: Long? = null,
    ) = BoundAccount(
        id = id,
        platform = Platform.of(id) ?: Platform.PDD,
        label = id,
        secret = "sealed",
        enabled = enabled,
        state = state,
        createdAt = 0L,
        lastSyncAt = lastSyncAt,
        lastFailureAt = lastFailureAt,
    )

    private fun decide(
        demo: Boolean = false,
        accounts: List<BoundAccount> = listOf(account()),
        syncing: Boolean = false,
        online: Boolean = true,
        now: Long = 100L * 60 * 1000,
    ) = decideAutoSync(
        demo = demo,
        accounts = accounts,
        syncing = syncing,
        online = online,
        now = now,
    )

    @Test
    fun `距上次成功不足 15 分钟 - 跳过`() {
        assertTrue(decide(accounts = listOf(account(lastSyncAt = 95L * 60_000))) is AutoSyncDecision.Skip)
    }

    @Test
    fun `距上次成功超过 15 分钟 - 跑`() {
        val run = decide(accounts = listOf(account(lastSyncAt = 80L * 60_000)))
        assertTrue(run is AutoSyncDecision.Run)
    }

    @Test
    fun `刚同步的平台和失败退避的平台不挡住另一个过期平台`() {
        val run = decide(accounts = listOf(
            account(id = "pdd", lastSyncAt = 95L * 60_000),
            account(id = "tb", lastFailureAt = 95L * 60_000),
            account(id = "jd", lastSyncAt = 70L * 60_000),
        )) as AutoSyncDecision.Run
        assertEquals(listOf("jd"), run.accounts.map { it.id })
    }

    @Test
    fun `演示模式 - 跳过`() {
        assertTrue(decide(demo = true) is AutoSyncDecision.Skip)
    }

    @Test
    fun `没有已绑定账号 - 跳过`() {
        assertTrue(decide(accounts = emptyList()) is AutoSyncDecision.Skip)
    }

    @Test
    fun `已有同步在跑 - 跳过`() {
        assertTrue(decide(syncing = true) is AutoSyncDecision.Skip)
    }

    @Test
    fun `设备无网络 - 跳过并给中性提示`() {
        val skip = decide(online = false) as AutoSyncDecision.Skip
        assertTrue(skip.offline)
    }

    @Test
    fun `BROKEN 与停用账号不参与自动同步`() {
        val skip = decide(
            accounts = listOf(
                account(id = "pdd", state = AccountState.BROKEN),
                account(id = "jd", enabled = false),
            ),
        ) as AutoSyncDecision.Skip
        assertTrue(skip.reason.contains("不可用"))
    }

    @Test
    fun `一个 BROKEN 一个正常 - 只跑正常的那个`() {
        val run = decide(
            accounts = listOf(
                account(id = "pdd", state = AccountState.BROKEN),
                account(id = "tb", state = AccountState.EXPIRED),
            ),
        ) as AutoSyncDecision.Run
        assertEquals(listOf("tb"), run.accounts.map { it.id })
    }

    @Test
    fun `上次瞬时失败不足 30 分钟 - 不重撞`() {
        assertTrue(decide(accounts = listOf(account(lastFailureAt = 90L * 60_000))) is AutoSyncDecision.Skip)
    }

    @Test
    fun `上次瞬时失败超过 30 分钟 - 自动再试`() {
        val run = decide(accounts = listOf(account(lastFailureAt = 60L * 60_000)))
        assertTrue(run is AutoSyncDecision.Run)
    }

    @Test
    fun `成功但零新增 - 文案是刚刚同步没有新件`() {
        assertEquals(
            "刚刚同步 · 没有新件",
            autoSyncMessage(AccountSyncResult(
                added = 0, updated = 0,
                skippedHistory = 0, skippedNoTracking = 0, skippedNoPoint = 0, skippedNoCode = 0,
                at = 0L,
            )),
        )
    }

    @Test
    fun `成功有新件 - 文案带新增更新数`() {
        assertEquals(
            "刚刚同步 · 新增 2 · 更新 1",
            autoSyncMessage(AccountSyncResult(
                added = 2, updated = 1,
                skippedHistory = 0, skippedNoTracking = 0, skippedNoPoint = 0, skippedNoCode = 0,
                at = 0L,
            )),
        )
    }
}
