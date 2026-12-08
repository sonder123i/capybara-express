package dev.showcode.core.account

import dev.showcode.core.CodeKind
import dev.showcode.core.Owner
import dev.showcode.core.Parcel
import dev.showcode.core.PointKind
import dev.showcode.core.Source
import dev.showcode.core.Stage
import dev.showcode.core.pointKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailGateTest {

    private val now = 10_000_000L
    private val sn = "261015-456000000060634"

    private fun parcel(
        code: String = "5-2-7712",
        tracking: String? = "465700000020382",
        stage: Stage = Stage.AT_STATION,
        picked: Boolean = false,
        retired: Boolean = false,
        lastSyncedAt: Long? = now - 60_000,
        orderSn: String = "261015-456000000060634",
    ) = Parcel(
        id = 1,
        code = code,
        lockerNo = null,
        carrier = "中通快递",
        pointKey = pointKey("菜鸟驿站·东门"),
        pointName = "菜鸟驿站·东门",
        pointKind = PointKind.STATION,
        owner = Owner.SELF,
        source = Source.ACCOUNT,
        receivedAt = 900,
        freeUntilAt = null,
        closesAtMinuteOfDay = null,
        picked = picked,
        pickedAt = null,
        raw = "",
        trackingNo = tracking,
        orderSn = orderSn,
        accountId = "pdd",
        stage = stage,
        codeKind = CodeKind.PICKUP,
        lastSyncedAt = lastSyncedAt,
        retired = retired,
    )

    private fun known(vararg rows: Parcel): Map<String, Parcel> =
        rows.associateBy { it.orderSn.orEmpty() }

    @Test
    fun `拼多多旧到站件可复核 新鲜详情等下一轮`() {
        assertTrue(needsPddStationRecheck(parcel(lastSyncedAt = null), now, force = false))
        assertFalse(needsPddStationRecheck(parcel(), now, force = false))
        assertTrue(needsPddStationRecheck(parcel(), now, force = true))
        assertFalse(needsPddStationRecheck(parcel(picked = true), now, force = true))
        assertFalse(needsPddStationRecheck(parcel(tracking = null), now, force = true))
    }

    @Test
    fun `拼多多旧件可在列表翻不到时分批复核并从上次进度继续`() {
        val rows = (1L..7L).associate { id ->
            val row = parcel(orderSn = "order-$id", lastSyncedAt = null).copy(id = id)
            requireNotNull(row.orderSn) to listOf(row)
        }
        val excluded = setOf("order-4")
        val first = pddStationRechecks(rows, excluded, 0, now, force = false, limit = 3)
        assertEquals(listOf(1L, 2L, 3L), first.map { it.cursor })

        // 即使第一轮详情都失败、库里一行没更新，第二轮也从后面开始。
        val second = pddStationRechecks(rows, excluded, first.last().cursor, now, force = false, limit = 3)
        assertEquals(listOf(5L, 6L, 7L), second.map { it.cursor })
        val wrapped = pddStationRechecks(rows, excluded, second.last().cursor, now, force = false, limit = 3)
        assertEquals(first, wrapped)
    }

    @Test
    fun `拼多多拆单复核同一订单一次且保留两个运单可供匹配`() {
        val first = parcel(lastSyncedAt = null)
        val sibling = first.copy(id = 2, trackingNo = "TRACK-SIBLING")
        val targets = pddStationRechecks(
            mapOf(sn to listOf(sibling, first)), emptySet(), 0, now, force = false, limit = 3,
        )
        assertEquals(1, targets.size)
        assertEquals(listOf(first, sibling), targets.single().parcels)
    }

    @Test
    fun `拼多多复核只接受同运单的明确取出或到站`() {
        val detail = requireNotNull(
            TraceParser.parse(
                Platform.PDD, "pdd", sn, "465700000020382",
                "已签收 2026-11-18 19:53:23 您的快件已从【菜鸟驿站】取出，" +
                    "待取件 2026-11-16 10:01:30 快件已送达【菜鸟驿站】，请及时取件。",
                now,
            ),
        )

        assertTrue(acceptsPddStationRecheck(parcel(), detail))
        assertTrue(acceptsPddStationRecheck(parcel(), detail.copy(stage = Stage.AT_STATION, explicitPickup = false)))
        assertFalse(acceptsPddStationRecheck(parcel(), detail.copy(trackingNo = "TRACK-SIBLING")))
        assertFalse(acceptsPddStationRecheck(parcel(), detail.copy(trackingNo = "")))
        assertFalse(acceptsPddStationRecheck(parcel(), detail.copy(explicitPickup = false)))
        assertFalse(acceptsPddStationRecheck(parcel(), detail.copy(fromListFallback = true)))
    }

    @Test
    fun `库里没有这一单 - 必须抓详情`() {
        assertTrue(detailNeeded(sn, Stage.IN_TRANSIT, emptyMap(), now))
    }

    @Test
    fun `已取的件 - 详情页没有任何用处`() {
        assertFalse(detailNeeded(sn, Stage.AT_STATION, known(parcel(picked = true)), now))
    }

    @Test
    fun `退休行重新出现 - 必须重抓才能复活`() {
        assertTrue(detailNeeded(sn, Stage.AT_STATION, known(parcel(retired = true)), now))
    }

    @Test
    fun `没有运单号 - 详情是唯一来源`() {
        assertTrue(detailNeeded(sn, Stage.IN_TRANSIT, known(parcel(tracking = null)), now))
    }

    @Test
    fun `到站却没码 - 照旧抓`() {
        assertTrue(
            detailNeeded(sn, Stage.AT_STATION, known(parcel(code = "")), now),
        )
    }

    @Test
    fun `在途没码是正常的 - 状态没变就跳过`() {
        assertFalse(
            detailNeeded(
                sn,
                Stage.IN_TRANSIT,
                known(parcel(code = "", stage = Stage.IN_TRANSIT)),
                now,
            ),
        )
    }

    @Test
    fun `列表说阶段变了 - 必须抓`() {
        assertTrue(
            detailNeeded(sn, Stage.AT_STATION, known(parcel(stage = Stage.IN_TRANSIT)), now),
        )
    }

    @Test
    fun `到站件超过短窗口也重抓 - 用户可能刚取走`() {
        assertFalse(
            detailNeeded(
                sn,
                Stage.AT_STATION,
                known(parcel(lastSyncedAt = now - 5 * 60_000)),
                now,
            ),
        )
        assertTrue(
            detailNeeded(
                sn,
                Stage.AT_STATION,
                known(parcel(lastSyncedAt = now - STATION_DETAIL_REUSE_MS - 1)),
                now,
            ),
        )
    }

    @Test
    fun `列表没有状态 - 阶段无从比较，只按时间自愈`() {
        assertFalse(detailNeeded(sn, null, known(parcel()), now))
        assertTrue(
            detailNeeded(
                sn,
                null,
                known(parcel(lastSyncedAt = now - DETAIL_REUSE_MS)),
                now,
            ),
        )
    }

    @Test
    fun `上次详情太旧 - 即使状态没变也重抓一次`() {
        assertTrue(
            detailNeeded(
                sn,
                Stage.AT_STATION,
                known(parcel(lastSyncedAt = now - DETAIL_REUSE_MS - 1)),
                now,
            ),
        )
    }

    @Test
    fun `没有上次同步时间 - 当作不知道，抓`() {
        assertTrue(detailNeeded(sn, Stage.AT_STATION, known(parcel(lastSyncedAt = null)), now))
    }

    @Test
    fun `在途派送中 - 超过 20 分钟就重抓_不受 6 小时窗口限制`() {
        assertTrue(
            detailNeeded(
                sn,
                Stage.IN_TRANSIT,
                known(parcel(code = "", stage = Stage.IN_TRANSIT, lastSyncedAt = now - TRANSIT_DETAIL_REUSE_MS - 1)),
                now,
            ),
        )
        assertFalse(
            detailNeeded(
                sn,
                Stage.DELIVERING,
                known(parcel(code = "", stage = Stage.DELIVERING, lastSyncedAt = now - 5 * 60_000)),
                now,
            ),
        )
    }

    @Test
    fun `列表文案到阶段 - 认不出就返回 null，不拿它下结论`() {
        assertEquals(Stage.AT_STATION, stageOfPrompt("待取件"))
        assertEquals(Stage.AT_STATION, stageOfPrompt("已到达驿站"))
        assertEquals(Stage.DELIVERING, stageOfPrompt("派送中"))
        assertEquals(Stage.IN_TRANSIT, stageOfPrompt("运输中"))
        assertEquals(Stage.IN_TRANSIT, stageOfPrompt("已发货"))
        assertNull(stageOfPrompt("待评价"))
        assertNull(stageOfPrompt(""))
    }
}
