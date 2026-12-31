package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import org.bukkit.block.BlockState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

class TileEntityCounterTest {
    private var snapshots = 0

    private fun chunk(size: Int): Chunk = Proxy.newProxyInstance(
        Chunk::class.java.classLoader,
        arrayOf(Chunk::class.java),
    ) { _, method, _ ->
        check(method.name == "getTileEntities")
        snapshots++
        arrayOfNulls<BlockState>(size)
    } as Chunk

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
