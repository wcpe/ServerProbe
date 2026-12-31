package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.ThreadedRegionizer
import io.papermc.paper.threadedregions.TickRegions.TickRegionData
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

private typealias NativeRegion = ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>

class FoliaNativeCenterTest {
    @Test
    fun `真实区域移动后即使计数相同也能按本轮位图选出中心`() {
        val regions = ThreadedRegionizer(4, 0.33, 1, 1, 4, null, Callbacks)
        val chunks = FoliaCenterChunks()
        val shift = chunks.shiftOf(regions)
        assertEquals(4, shift)
        val positions = mutableSetOf<Pair<Int, Int>>()
        for (x in -15..15) for (z in -15..15) {
            regions.addChunk(x, z)
            positions.add(x to z)
        }
        repeat(300) {
            val x = it % 31 - 15
            val z = 1 + it / 31
            regions.removeChunk(x, z)
            positions.remove(x to z)
            regions.addChunk(x, z + 15)
            positions.add(x to z + 15)
            chunks.reset()
            var center: FoliaCenterChunks.Center? = null
            regions.computeForAllRegions { region -> center = checkNotNull(chunks.snapshot(region, shift)) }
            val sorted = positions.sortedWith(compareBy({ it.second }, { it.first }))
            assertEquals(sorted[sorted.size / 2], checkNotNull(center).coordinates())
        }
    }

    /** 内核允许数据回调返回空值，本测试只操作区块拓扑。 */
    private object Callbacks : ThreadedRegionizer.RegionCallbacks<TickRegionData, TickRegionSectionData> {
        override fun createNewSectionData(x: Int, z: Int, shift: Int): TickRegionSectionData? = null
        override fun createNewData(region: NativeRegion): TickRegionData? = null
        override fun onRegionCreate(region: NativeRegion) = Unit
        override fun onRegionDestroy(region: NativeRegion) = Unit
        override fun onRegionActive(region: NativeRegion) = Unit
        override fun onRegionInactive(region: NativeRegion) = Unit
    }
}
