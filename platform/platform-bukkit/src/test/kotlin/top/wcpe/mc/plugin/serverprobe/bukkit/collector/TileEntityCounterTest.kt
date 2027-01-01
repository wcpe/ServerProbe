package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.BukkitServerStateCollector
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ServerOpsStatusReader
import java.lang.reflect.Proxy

class TileEntityCounterTest {
    private var snapshots = 0

    private fun chunk(size: Int): Chunk = Proxy.newProxyInstance(
        Chunk::class.java.classLoader,
        arrayOf(Chunk::class.java),
    ) { _, method, _ ->
        check(method.name == "getTileEntities")
        snapshots++
        if (size < 0) error("区块不可用")
        arrayOfNulls<BlockState>(size)
    } as Chunk

    @Test
    fun `类型统计遵守取样上限且过滤失败时不合入半块`() {
        val block = Proxy.newProxyInstance(
            Block::class.java.classLoader, arrayOf(Block::class.java),
        ) { _, method, _ ->
            check(method.name == "getType")
            Material.CHEST
        } as Block
        val broken = chunk(3)
        val reader = TileEntityCounter { current, predicate ->
            assertFalse(predicate.test(block))
            if (current === broken) error("模拟读取异常")
            true
        }
        val types = reader.sampleTypes(arrayOf(chunk(2), broken, chunk(1), chunk(4)), 3)
        assertEquals(mapOf("CHEST" to 2, "UNKNOWN" to 3), types)
        assertEquals(1, snapshots)
    }

    @Test
    fun `桥接计数只回退读取失败的区块且不会保留已统计的半块`() {
        val broken = chunk(3)
        val reader = TileEntityCounter { current, predicate ->
            predicate.test(Any())
            if (current === broken) error("过滤时区块发生变化")
            true
        }
        assertEquals(5, reader.countAvailable(arrayOf(chunk(10), broken, chunk(12))))
        assertEquals(1, snapshots)
        assertThrows(IllegalStateException::class.java) { reader.count(arrayOf(broken)) }
    }

    @Test
    fun `实时状态只枚举一次，查询失败保持各自的降级方式`() {
        var calls = 0
        val world = Proxy.newProxyInstance(
            World::class.java.classLoader, arrayOf(World::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> "测试世界"
                "getEnvironment" -> World.Environment.NORMAL
                "getLoadedChunks" -> {
                    calls++
                    arrayOf(chunk(2), chunk(-1), chunk(4))
                }
                else -> error("模拟未提供的可选字段")
            }
        } as World
        val summary = ServerOpsStatusReader.worldSummary(world)
        assertEquals(1, calls)
        assertEquals(3, summary.loadedChunks)
        assertEquals(-1, summary.tileEntities)
        val entry = BukkitServerStateCollector.worldEntry(world, false) { null } as BukkitServerStateCollector.WorldEntry.Bukkit
        assertEquals(2, calls)
        assertEquals(3, entry.loadedChunks)
        assertEquals(6, entry.tileEntities)
    }

    @Test
    fun `按已加载区块计数而不构造任何方块状态`() {
        val first = chunk(2)
        val second = chunk(4)
        val counter = TileEntityCounter { chunk, visitor ->
            repeat(if (chunk === first) 2 else 4) { assertFalse(visitor.test(Any())) }
            true
        }
        assertEquals(0, counter.count(emptyArray()))
        assertEquals(6, counter.count(arrayOf(first, second)))
        assertEquals(4, counter.count(arrayOf(second)))
        assertEquals(0, snapshots)
    }

    @Test
    fun `部分访问后降级仍保留完整计数且下轮不重复探测`() {
        val chunks = arrayOf(chunk(2), chunk(4))
        for (failure in listOf(NoSuchMethodError(), AbstractMethodError(), UnsupportedOperationException(), null)) {
            var calls = 0
            val counter = TileEntityCounter { _, visitor ->
                calls++
                visitor.test(Any())
                if (calls == 1) true else if (failure == null) false else throw failure
            }
            assertEquals(6, counter.count(chunks))
            assertEquals(6, counter.count(chunks))
            assertEquals(2, calls)
        }
        assertEquals(16, snapshots)
    }

    @Test
    fun `采集异常不能被当成版本不支持而静默掩盖`() {
        val chunk = chunk(1)
        val counter = TileEntityCounter { _, _ -> error("业务读取失败") }
        assertThrows(IllegalStateException::class.java) { counter.count(arrayOf(chunk)) }
        assertEquals(0, snapshots)
    }
}
