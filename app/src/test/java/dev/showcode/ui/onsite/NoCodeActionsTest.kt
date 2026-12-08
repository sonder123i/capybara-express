package dev.showcode.ui.onsite

import dev.showcode.R
import dev.showcode.core.CodeKind
import dev.showcode.core.DeepLinkLadder
import dev.showcode.core.EntryPurpose
import dev.showcode.core.LaunchOutcome
import dev.showcode.core.Owner
import dev.showcode.core.Parcel
import dev.showcode.core.PointKind
import dev.showcode.core.Source
import dev.showcode.core.account.Platform
import dev.showcode.ui.trackingLookupFeedback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Test

class NoCodeActionsTest {

    private fun parcel(
        code: String,
        kind: CodeKind = CodeKind.PICKUP,
        tracking: String? = "79140000040095",
        accountId: String? = null,
    ) = Parcel(
        id = 1,
        code = code,
        lockerNo = null,
        carrier = "中通快递",
        pointKey = "cndm",
        pointName = "菜鸟驿站·东门",
        pointKind = PointKind.STATION,
        owner = Owner.SELF,
        source = Source.ACCOUNT,
        receivedAt = 1_000,
        freeUntilAt = null,
        closesAtMinuteOfDay = null,
        picked = false,
        pickedAt = null,
        raw = "",
        trackingNo = tracking,
        accountId = accountId,
        codeKind = kind,
    )

    @Test
    fun `后五位的件可以打开原平台 复制的是完整运单号`() {
        val lookup = pickupLookupFor(parcel(code = "40095", kind = CodeKind.SUFFIX, accountId = "pdd"))
        assertEquals(PickupLookup(Platform.PDD, "79140000040095"), lookup)
    }

    @Test
    fun `只有运单号时仍可以复制 不会猜测平台`() {
        val lookup = pickupLookupFor(parcel(code = "", kind = CodeKind.NONE, accountId = "unknown"))
        assertEquals(PickupLookup(null, "79140000040095"), lookup)
    }

    @Test
    fun `真取件码的件保持干净`() {
        assertNull(pickupLookupFor(parcel(code = "6-5-15031", accountId = "tb")))
    }

    @Test
    fun `没有运单号仍可查看知道来源的订单`() {
        assertEquals(PickupLookup(Platform.JD, null), pickupLookupFor(parcel(code = "", tracking = null, accountId = "jd")))
        assertNull(pickupLookupFor(parcel(code = "", tracking = "  ")))
    }

    @Test
    fun `三家平台的包裹都有待取或订单入口`() {
        val packages = mapOf(
            Platform.TB to DeepLinkLadder.TAOBAO,
            Platform.PDD to DeepLinkLadder.PINDUODUO,
            Platform.JD to DeepLinkLadder.JD,
        )
        for ((platform, expectedPackage) in packages) {
            val lookup = pickupLookupFor(parcel(code = "", tracking = null, accountId = platform.id))
            val pkg = DeepLinkLadder.packageForPlatform(lookup?.platform?.id)
            assertEquals(expectedPackage, pkg)
            assertFalse(DeepLinkLadder.deepLinksFor(pkg, EntryPurpose.PENDING).isEmpty())
        }
    }

    @Test
    fun `演示的来源标识仅用于演示预览`() {
        val example = parcel(code = "", tracking = null, accountId = "demo-tb")
        assertEquals(PickupLookup(Platform.TB, null), pickupLookupFor(example, isDemo = true))
        assertNull(pickupLookupFor(example))
    }

    @Test
    fun `落到首页 未安装和被拦住分别给反馈`() {
        assertNull(trackingLookupFeedback(LaunchOutcome.Opened))
        assertEquals(R.string.onsite_lookup_opened_home, trackingLookupFeedback(LaunchOutcome.OpenedHome))
        assertEquals(R.string.onsite_lookup_not_installed, trackingLookupFeedback(LaunchOutcome.NotInstalled))
        assertEquals(R.string.onsite_lookup_blocked, trackingLookupFeedback(LaunchOutcome.Blocked))
    }
}
