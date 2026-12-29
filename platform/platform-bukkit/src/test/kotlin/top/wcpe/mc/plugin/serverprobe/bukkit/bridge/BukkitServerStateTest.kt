package top.wcpe.mc.plugin.serverprobe.bukkit.bridge

import org.bukkit.Difficulty
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.bridge.BridgeCommandResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.BukkitServerStateCollector.WorldEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.WorldRegionStats
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommand
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandHandler
import java.lang.reflect.Proxy

class BukkitServerStateTest {

    @Test
    fun `托管身份晚于 IOC 就绪时只接收只读快照`() {
        val seen = mutableListOf<String>()
        val delegate = object : BridgeCommandHandler {
            override fun handle(command: BridgeCommand): BridgeCommandResult {
                seen += command.action
                return BridgeCommandResult.ok("{}")
            }
        }
        var ready = false
        val route = BukkitBridgeCommandHandler.forBridge(delegate) { ready }
        val query = BridgeCommand("query_state", "", "", "r1")
        assertFalse(route.handle(query).success)
        ready = true
        assertTrue(route.handle(query).success)
        for (action in listOf("kick", "ban", "unban", "whitelist_add", "whitelist_remove", "list", "whitelist_list", "unknown")) {
            assertFalse(route.handle(query.copy(action = action)).success)
        }
        ready = false
        assertFalse(route.handle(query).success)
        assertEquals(listOf("query_state"), seen)
        assertSame(delegate, BukkitBridgeCommandHandler.forBridge(delegate) { true })
    }

    @Test
    fun `Folia 世界只读区域汇总且缺测不补零`() {
        val calls = mutableListOf<String>()
        val world = testWorld(calls)
        val entry = BukkitServerStateCollector.worldEntry(world, true) { name ->
            assertEquals("test", name)
            WorldRegionStats(entityCount = 8, chunkCount = 35, playerCount = 0)
        } as WorldEntry.Folia
        assertEquals(8, entry.entities)
        assertEquals(35, entry.loadedChunks)
        assertEquals(0, entry.players)
        assertNull(entry.tileEntities)
        val unavailable = BukkitServerStateCollector.worldEntry(world, true) { null } as WorldEntry.Folia
        assertNull(unavailable.loadedChunks)
        assertNull(unavailable.entities)
        assertNull(unavailable.players)
        assertNull(unavailable.tileEntities)
        assertTrue(calls.all { it in setOf("getName", "getEnvironment", "getDifficulty") }, calls.toString())
    }

    @Test
    fun `普通 Bukkit 的世界仍从原生接口采样`() {
        val entry = BukkitServerStateCollector.worldEntry(testWorld(mutableListOf()), false) {
            error("不应读取 Folia 汇总")
        } as WorldEntry.Bukkit
        assertEquals(0, entry.loadedChunks)
        assertEquals(0, entry.entities)
        assertEquals(0, entry.players)
        assertEquals(0, entry.tileEntities)
        assertEquals(12L, entry.seed)
    }

    private interface TestWorld : World

    private fun testWorld(calls: MutableList<String>): World = Proxy.newProxyInstance(
        TestWorld::class.java.classLoader, arrayOf(TestWorld::class.java),
    ) { _, method, _ ->
        calls += method.name
        when (method.name) {
            "getName" -> "test"
            "getEnvironment" -> World.Environment.NORMAL
            "getDifficulty" -> Difficulty.NORMAL
            "getSeed" -> 12L
            "getLoadedChunks" -> emptyArray<org.bukkit.Chunk>()
            "getEntities", "getPlayers" -> emptyList<Any>()
            else -> error("意外访问 ${method.name}")
        }
    } as World
}
