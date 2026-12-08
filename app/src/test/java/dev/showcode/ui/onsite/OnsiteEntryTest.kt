package dev.showcode.ui.onsite

import dev.showcode.core.Owner
import dev.showcode.data.DemoData
import org.junit.Assert.assertEquals
import org.junit.Test

class OnsiteEntryTest {
    private val station = DemoData.parcels(1_700_000_000_000L)
        .groupBy { it.pointKey }.values.first { it.size >= 3 }

    @Test
    fun `从第二件或第三件打开时从对应位置开始`() {
        val own = station.map { it.copy(owner = Owner.SELF) }
        assertEquals(OnsiteEntry(Owner.SELF, 1, true), onsiteEntry(own, own[1].id))
        assertEquals(OnsiteEntry(Owner.SELF, 2, true), onsiteEntry(own, own[2].id))
    }

    @Test
    fun `点中代取件时直接定位其分组和组内页码`() {
        val items = station.mapIndexed { index, parcel ->
            parcel.copy(owner = if (index == 0) Owner.SELF else Owner.FAMILY)
        }
        assertEquals(OnsiteEntry(Owner.FAMILY, 1, true), onsiteEntry(items, items[2].id))
        assertEquals(OnsiteEntry(Owner.SELF, 0, false), onsiteEntry(items, null))
    }
}
