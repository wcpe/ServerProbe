package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.Server
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.BukkitServerStateCollector
import java.lang.reflect.Array
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/**
 * Folia 已观测 region 服务的采样、时效与状态快照契约测试。
 */
class FoliaObservedRegionServiceTest {

    /** 仅用于构造不会触发 Bukkit 默认实现的测试世界。 */
    private interface TestWorld : World

    @Test
    fun `无人区域仅计入汇总和存活，活跃区域在枚举锁外读取报告`() = withWorld {
        val service = FoliaObservedRegionService()
        val reader = RecordingReader()
        setPrivateField(service, "reader", reader)
        setPrivateField(service, "buffer", FoliaRegionTickBuffer())
        assertTrue(sampleOnce(service))

        assertEquals(WorldRegionStats(11, 33, 1), service.worldRegionStats("world"))
        assertEquals(listOf(1L), reader.reports)
        assertEquals(0, reader.reportsInsideLock)
        assertEquals(1L, service.snapshot().regions.single().foliaRegionId)

        reader.players = 0
        assertTrue(sampleOnce(service))
        assertEquals(WorldRegionStats(11, 33, 0), service.worldRegionStats("world"))
        assertEquals(1L, service.snapshot().regions.single().foliaRegionId)
        assertEquals(listOf(1L), reader.reports)

        reader.present = false
        assertTrue(sampleOnce(service))
        assertEquals(0, service.snapshot().regions.size)
        assertEquals(WorldRegionStats(7, 22, 0), service.worldRegionStats("world"))

        reader.empty = true
        assertTrue(sampleOnce(service))
        assertNull(service.worldRegionStats("world"), "完全没有区域时不能伪造有效零值")
    }

    @Test
    fun `同一区域区块数不变时中心移出再移回应逐次建立新序列`() = withWorld {
        val service = FoliaObservedRegionService()
        val reader = RecordingReader()
        setPrivateField(service, "reader", reader)
        setPrivateField(service, "buffer", FoliaRegionTickBuffer())
        val positions = listOf(5, 6, 5)
        val samples = positions.map { x ->
            reader.centerX = x
            assertTrue(sampleOnce(service))
            service.snapshot().regions.single()
        }
        assertEquals(positions, samples.map { it.centerChunkX })
        assertEquals(setOf(1L), samples.map { it.foliaRegionId }.toSet())
        assertEquals(setOf(11), samples.map { it.chunkCount }.toSet())
        assertEquals(3, samples.map { it.regionSequence }.distinct().size)
    }

    private class RecordingReader : FoliaRegionReader {
        var centerX = 5
        var empty = false
        var zeroCounts = false
        var present = true
        var players = 1
        var failure: Throwable? = null
        var reportsInsideLock = 0
        val reports = mutableListOf<Any>()
        private var enumerating = false

        override fun forEachRegion(world: World, consumer: (FoliaRegionReader.RegionSnapshot) -> Unit) {
            if (empty) return
            if (zeroCounts) {
                consumer(FoliaRegionReader.RegionSnapshot(1, "world", centerX, 8, 0, 0, 0, 1L))
                return
            }
            enumerating = true
            if (present) consumer(FoliaRegionReader.RegionSnapshot(1, "world", centerX, 8, players, 4, 11, 1L))
            failure?.let { throw it }
            consumer(FoliaRegionReader.RegionSnapshot(2, "world", null, null, 0, 7, 22, 2L))
            enumerating = false
        }

        override fun tickReport1m(handle: Any, nowNanos: Long): FoliaRegionReader.TickReport? {
            reports.add(handle)
            if (enumerating) reportsInsideLock++
            return null
        }
    }

    @Test
    fun `普通采样失败立即撤下旧计数且不发布半轮，恢复后真实零值仍可见`() = withWorld {
        val service = FoliaObservedRegionService().apply { nanoTime = { 0L } }
        val reader = RecordingReader()
        setPrivateField(service, "reader", reader)
        setPrivateField(service, "buffer", FoliaRegionTickBuffer())
        assertMissingCounts(service)
        assertTrue(sampleOnce(service))
        val first = service.worldStatsSnapshot()
        val before = worldJson(service)
        assertEquals(1, before["players"].asInt)
        assertEquals(11, before["entities"].asInt)
        assertEquals(33, before["loadedChunks"].asInt)
        assertTrue(before["tileEntities"].isJsonNull)

        reader.failure = IllegalStateException("测试用采样中断")
        repeat(3) {
            assertTrue(sampleOnce(service), "普通采样失败仍应继续下一轮")
            assertMissingCounts(service)
        }
        reader.failure = null
        reader.zeroCounts = true
        assertTrue(sampleOnce(service))
        val recovered = worldJson(service)
        assertEquals(0, recovered["players"].asInt)
        assertEquals(0, recovered["entities"].asInt)
        assertEquals(0, recovered["loadedChunks"].asInt)
        assertTrue(recovered["tileEntities"].isJsonNull)
        assertEquals(WorldRegionStats(11, 33, 1), first["world"], "已开始的查询仍使用同一轮统计")
    }

    @Test
    fun `不再采样时满三个周期即过期，重新采集后恢复，停止立即失效`() = withWorld {
        var now = 0L
        val service = FoliaObservedRegionService().apply { nanoTime = { now } }
        setPrivateField(service, "reader", RecordingReader())
        setPrivateField(service, "buffer", FoliaRegionTickBuffer())
        assertTrue(sampleOnce(service))
        now = TimeUnit.SECONDS.toNanos(3) - 1
        assertEquals(1, worldJson(service)["players"].asInt)
        now++
        assertMissingCounts(service)
        assertTrue(sampleOnce(service))
        assertEquals(1, worldJson(service)["players"].asInt)
        service.stop()
        assertMissingCounts(service)
    }

    @Test
    fun `region 链路熔断后世界汇总不再返回旧值`() = withWorld {
        val service = FoliaObservedRegionService()
        val reader = RecordingReader()
        setPrivateField(service, "reader", reader)
        setPrivateField(service, "buffer", FoliaRegionTickBuffer())
        assertTrue(sampleOnce(service))
        assertEquals(1, service.worldRegionStats("world")?.playerCount)

        reader.failure = LinkageError("测试用 region 链路断裂")
        assertFalse(sampleOnce(service), "链接失败应熔断")
        assertMissingCounts(service)
    }

    private fun assertMissingCounts(service: FoliaObservedRegionService) {
        assertNull(service.worldRegionStats("world"))
        val world = worldJson(service)
        for (key in listOf("players", "entities", "loadedChunks", "tileEntities")) {
            assertTrue(world[key].isJsonNull, key)
        }
    }

    private fun worldJson(service: FoliaObservedRegionService): JsonObject {
        val snapshot = BukkitServerStateCollector.capture(true, service.worldStatsSnapshot()::get)
        val json = BukkitServerStateCollector.collectJson(snapshot)
        val state = JsonParser.parseString(json).asJsonObject
        assertFalse(state.has("scheduler"))
        val world = state["worlds"].asJsonObject["items"].asJsonArray.single().asJsonObject
        assertEquals(
            setOf("name", "environment", "difficulty", "loadedChunks", "entities", "players", "tileEntities"),
            world.keySet(),
        )
        return world
    }

    private fun withWorld(test: () -> Unit) {
        try {
            var worlds: List<World> = emptyList()
            val server = Proxy.newProxyInstance(
                Server::class.java.classLoader,
                arrayOf(Server::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getLogger" -> Logger.getAnonymousLogger()
                    "getName" -> "测试服务器"
                    "getVersion" -> "测试版本"
                    "getBukkitVersion" -> "测试 API"
                    "getWorlds" -> worlds
                    else -> defaultValue(method.returnType)
                }
            } as Server
            Bukkit.setServer(server)
            val world = Proxy.newProxyInstance(
                TestWorld::class.java.classLoader,
                arrayOf(TestWorld::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getName" -> "world"
                    "getEnvironment" -> World.Environment.NORMAL
                    "getDifficulty" -> Difficulty.NORMAL
                    else -> defaultValue(method.returnType)
                }
            } as World
            worlds = listOf(world)

            test()
        } finally {
            Bukkit::class.java.getDeclaredField("server").apply {
                isAccessible = true
                set(null, null)
            }
        }
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0.0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        java.lang.Void.TYPE -> null
        else -> if (type.isArray) Array.newInstance(type.componentType, 0) else null
    }

    private fun setPrivateField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
    }

    private fun sampleOnce(service: FoliaObservedRegionService): Boolean =
        service.javaClass.getDeclaredMethod("sampleOnce").apply {
            isAccessible = true
        }.invoke(service) as Boolean
}
