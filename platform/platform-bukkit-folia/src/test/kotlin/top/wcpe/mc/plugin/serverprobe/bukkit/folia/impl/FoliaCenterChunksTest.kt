package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionReader.RegionSnapshot
import kotlin.random.Random

class FoliaCenterChunksTest {
    @Test
    fun `位图中心等价于有符号 Z X 排序的上中位数`() {
        val random = Random(905)
        val chunks = FoliaCenterChunks()
        for (shift in 0..7) {
            val width = 1 shl shift
            repeat(12) {
                chunks.reset()
                val expected = mutableListOf<Pair<Int, Int>>()
                for (sectionX in -3..3) {
                    val sectionZ = random.nextInt(-1, 2)
                    val bits = LongArray(maxOf(1, width * width / 64))
                    repeat(random.nextInt(1, 160)) {
                        val x = random.nextInt(width)
                        val z = random.nextInt(width)
                        val offset = x + z * width
                        val bit = 1L shl (offset and 63)
                        if (bits[offset / 64] and bit == 0L) {
                            expected.add(sectionX * width + x to sectionZ * width + z)
                            bits[offset / 64] = bits[offset / 64] or bit
                        }
                    }
                    assertTrue(chunks.append(sectionX, sectionZ, shift, bits))
                    bits.fill(0)
                }
                expected.sortWith(compareBy({ it.second }, { it.first }))
                assertEquals(expected[expected.size / 2], chunks.centerSince(0, shift).coordinates())
            }
        }
    }

    @Test
    fun `区域位图独立并保持空值，下一轮同数量移动后重新计算`() {
        val chunks = FoliaCenterChunks()
        assertTrue(chunks.append(0, 0, 3, longArrayOf(Long.MIN_VALUE)))
        val first = chunks.centerSince(0, 3)
        val empty = chunks.centerSince(2, 3)
        repeat(240) { assertTrue(chunks.append(-1, -it, 3, longArrayOf(-1))) }
        assertEquals(7 to 7, first.coordinates())
        assertNull(empty.coordinates())
        chunks.reset()
        assertTrue(chunks.append(-1, 0, 3, longArrayOf(1L)))
        assertEquals(-8 to 0, chunks.centerSince(0, 3).coordinates())
        assertFalse(chunks.append(0, 0, 4, longArrayOf(1L)))
        assertFalse(chunks.append(0, 0, -1, longArrayOf(1L)))
    }

    @Test
    fun `只在锁内复制活跃位图且空快照不再调用原生中心`() {
        val chunks = FoliaCenterChunks()
        val snapshot = RegionSnapshot(1, "world", null, null, 1, 8, 11, Any())
        val regions = listOf(snapshot, snapshot.copy(internalId = 2, playerCount = 0), snapshot.copy(internalId = 3))
        var enumerating = false
        val result = mutableListOf<RegionSnapshot>()
        forEachRegionSnapshot<RegionSnapshot>(
            enumerate = { visit ->
                enumerating = true
                regions.forEach(visit::accept)
                enumerating = false
            },
            capture = { it },
            centerOf = { error("有效快照无需重新加锁") },
            captureCenter = {
                assertTrue(enumerating)
                when (it.internalId) {
                    1L -> {
                        chunks.append(-1, 0, 3, longArrayOf(1L))
                        chunks.centerSince(0, 3)
                    }
                    3L -> chunks.centerSince(2, 3)
                    else -> error("不应读取无人区域")
                }
            },
            consumer = {
                assertFalse(enumerating)
                result.add(it)
            },
        )
        assertEquals(listOf(snapshot.copy(centerChunkX = -8, centerChunkZ = 0), regions[1], regions[2]), result)
    }
}
