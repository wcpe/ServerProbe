package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.WorldRegionStats
import java.lang.reflect.Proxy
import java.time.Duration

class BukkitWorldCollectorTest {
    private interface TestWorld : World

    private val calls = mutableListOf<String>()
    private val worlds = listOf(world("主世界"), world("空世界"))

    @Test
    fun `缺统计不等区域线程且下轮可恢复，已有零值不触发回退`() {
        val collector = BukkitWorldCollector()
        var rounds = 0
        collector.worldRegionStatsProvider = {
            rounds++
            mapOf("空世界" to WorldRegionStats(0, 0, 0))
        }
        assertTimeout(Duration.ofSeconds(2)) { collector.sampleWorlds(worlds, folia = true, withTypes = true) }
        assertEquals(1, rounds, "同一批世界应使用同一轮统计")
        val values = collector.collect()
        assertEquals(listOf(-1, 0), values.map { it.loadedChunks })
        assertEquals(listOf(-1, 0), values.map { it.entityCount })
        assertEquals(-1, values.first().tileEntityCount)
        assertNull(values.first().entitiesByType)
        collector.worldRegionStatsProvider = { listOf("主世界", "空世界").associateWith { WorldRegionStats(9, 12, 2) } }
        collector.sampleWorlds(worlds, folia = true, withTypes = true)
        assertEquals(listOf(12, 12), collector.collect().map { it.loadedChunks })
        assertEquals(listOf(9, 9), collector.collect().map { it.entityCount })
        assertEquals(setOf("getName"), calls.toSet(), "全局线程不得定位出生点、调度区域回退或直接遍历区块")
    }

    @Test
    fun `普通平台仍直接读世界而不采用区域汇总`() {
        val collector = BukkitWorldCollector()
        collector.worldRegionStatsProvider = { error("普通平台无需读取区域统计") }
        collector.sampleWorlds(worlds, folia = false, withTypes = false)
        assertEquals(listOf(0, 0), collector.collect().map { it.loadedChunks })
        assertEquals(listOf(0, 0), collector.collect().map { it.tileEntityCount })
        assertEquals(2, calls.count { it == "getLoadedChunks" })
    }

    private fun world(name: String): World = Proxy.newProxyInstance(
        TestWorld::class.java.classLoader,
        arrayOf(TestWorld::class.java),
    ) { _, method, _ ->
        calls.add(method.name)
        when (method.name) {
            "getName" -> name
            "getLoadedChunks" -> emptyArray<Chunk>()
            "getEntities" -> emptyList<Any>()
            else -> error("未预期的世界访问：${method.name}")
        }
    } as World
}
