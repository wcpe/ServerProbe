package top.wcpe.mc.plugin.serverprobe.e2e

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TerrainAreaTest {
    @Test
    fun `出生区按区块坐标覆盖四角且每个区块只排一次`() {
        val area = TerrainArea("world", -7, 9, 2)
        val points = (0 until area.size).map(area::at)
        assertEquals(25, points.toSet().size)
        assertEquals(-9 to 7, points.first())
        assertEquals(-7 to 9, points[12])
        assertEquals(-5 to 11, points.last())
        assertFailsWith<IllegalArgumentException> { area.at(area.size) }
    }
}
