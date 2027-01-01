package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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
    fun `Folia 不刷新世界名也能撤下失效计数并在下一轮恢复`() {
        val collector = BukkitWorldCollector()
        var rounds = 0
        var stats = mapOf("主世界" to WorldRegionStats(9, 12, 2), "空世界" to WorldRegionStats(0, 0, 0))
        collector.worldRegionStatsProvider = {
            rounds++
            stats
        }
        assertTimeout(Duration.ofSeconds(2)) { collector.sampleWorlds(worlds, folia = true, withTypes = true) }
        assertEquals(0, rounds, "全局线程只需刷新世界名")
        assertEquals(listOf("getName", "getName"), calls)
        calls.clear()

        val first = collector.collect()
        assertEquals(1, rounds, "多个世界应使用同一轮统计")
        assertEquals(listOf(12, 0), first.map { it.loadedChunks })
        assertEquals(listOf(9, 0), first.map { it.entityCount })
        assertEquals(-1, first.first().tileEntityCount)
        assertNull(first.first().entitiesByType)

        stats = emptyMap()
        val missing = collector.collect()
        assertEquals(listOf(-1, -1), missing.map { it.loadedChunks })
        assertEquals(listOf(-1, -1), missing.map { it.entityCount })
        assertEquals(12, first.first().loadedChunks, "已发布的快照应保持不变")

        stats = mapOf("主世界" to WorldRegionStats(3, 4, 0))
        val recovered = collector.collect()
        assertEquals(listOf(4, -1), recovered.map { it.loadedChunks })
        assertEquals(listOf(3, -1), recovered.map { it.entityCount })
        assertEquals(3, rounds, "每次采集只读一轮汇总")
        assertEquals(emptyList<String>(), calls, "异步采集不得再访问世界对象")
    }

    @Test
    fun `Folia 未注入区域服务时仍保留全局线程刷新的世界名`() {
        val collector = BukkitWorldCollector()
        collector.sampleWorlds(worlds, folia = true, withTypes = false)
        assertEquals(listOf("主世界", "空世界"), collector.collect().map { it.name })
        collector.sampleWorlds(worlds.takeLast(1), folia = true, withTypes = false)
        val remaining = collector.collect().single()
        assertEquals("空世界", remaining.name)
        assertEquals(-1, remaining.loadedChunks)
        assertEquals(-1, remaining.entityCount)
    }

    @Test
    fun `普通平台仍直接读世界而不采用区域汇总`() {
        val collector = BukkitWorldCollector()
        collector.clock = java.util.function.LongSupplier { 0L }
        collector.worldRegionStatsProvider = { error("普通平台无需读取区域统计") }
        collector.sampleWorlds(worlds, folia = false, withTypes = false)
        val cached = collector.collect()
        assertSame(cached, collector.collect())
        assertEquals(listOf(0, 0), cached.map { it.loadedChunks })
        assertEquals(listOf(0, 0), cached.map { it.tileEntityCount })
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
