package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import org.bukkit.World
import org.bukkit.block.BlockState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.platform.service.PlatformExecutor
import java.lang.reflect.Proxy
import java.util.function.LongSupplier
import java.util.function.Predicate

/** 使用可控时间和实际接口回调验证配额、窗口切换及卸载，不依赖机器速度。 */
class BukkitWorldScanTest {
    private interface TestWorld : World

    private class Job(val run: () -> Unit) : PlatformExecutor.PlatformTask {
        var cancelled = false
        override fun cancel() { cancelled = true }
    }

    private val reads = mutableListOf<Int>()
    private val unloaded = mutableSetOf<Int>()
    private val jobs = mutableListOf<Job>()
    private var now = 0L
    private var cost = 0L
    private var enumerationCost = 0L
    private val clock = LongSupplier { now }
    private val collector = BukkitWorldCollector().also { probe ->
        probe.clock = clock
        probe.schedule = { run -> Job(run).also(jobs::add) }
    }

    private fun chunk(id: Int): Chunk = Proxy.newProxyInstance(
        Chunk::class.java.classLoader, arrayOf(Chunk::class.java),
    ) { _, method, args ->
        when (method.name) {
            "isLoaded" -> id !in unloaded
            "getTileEntities" -> {
                check(id !in unloaded) { "不应重新加载区块" }
                reads += id
                now += cost
                if (args == null) {
                    arrayOfNulls<BlockState>(1)
                } else {
                    @Suppress("UNCHECKED_CAST")
                    val predicate = args[0] as Predicate<Any>
                    assertFalse(predicate.test(Any()))
                    emptyList<BlockState>()
                }
            }
            else -> error("多余的区块访问 ${method.name}")
        }
    } as Chunk

    private fun world(name: String, ids: IntRange): World = Proxy.newProxyInstance(
        TestWorld::class.java.classLoader, arrayOf(TestWorld::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getName" -> name
            "getLoadedChunks" -> {
                now += enumerationCost
                ids.map(::chunk).toTypedArray()
            }
            "getEntities" -> emptyList<Any>()
            else -> error("多余的世界访问 ${method.name}")
        }
    } as World

    @Test
    fun `多个世界共用一次额度，整轮完成前仍可读取完整旧缓存`() {
        collector.sampleWorlds(listOf(world("旧", 1..1)), false, false, 2)
        val previous = collector.collect()
        reads.clear()
        val worlds = listOf(world("一", 1..3), world("二", 4..5))
        collector.currentWorlds = { worlds }
        collector.sampleWorlds(worlds, false, false, 2)
        assertEquals(listOf(1, 2), reads)
        assertSame(previous, collector.collect())
        collector.sampleWorlds(worlds, false, false, 2)
        val job = jobs.single()
        job.run()
        assertEquals(listOf(1, 2, 3, 4), reads)
        assertSame(previous, collector.collect())
        job.run()
        assertTrue(job.cancelled)
        assertEquals(listOf(3, 2), collector.collect().map { it.loadedChunks })
        assertEquals(listOf(3, 2), collector.collect().map { it.tileEntityCount })
        job.run()
        assertEquals(listOf(1, 2, 3, 4, 5), reads)
        assertEquals(1, previous.single().tileEntityCount)
    }

    @Test
    fun `软预算到达后让出并跳过续采前已卸载的区块`() {
        val worlds = listOf(world("区块", 1..5))
        cost = 600_000
        val scan = BukkitWorldScan(worlds, false, 64, TileEntityCounter(), clock)
        assertNull(scan.advance(worlds))
        assertEquals(listOf(1, 2), reads)
        unloaded.add(3)
        cost = 0
        val result = checkNotNull(scan.advance(worlds)).single()
        assertEquals(listOf(1, 2, 4, 5), reads)
        assertEquals(4, result.loadedChunks)
        assertEquals(4, result.tileEntityCount)
    }

    @Test
    fun `枚举空世界耗尽预算后也要延后读取实体且不重复枚举`() {
        enumerationCost = 1_200_000
        val worlds = listOf(world("空", IntRange.EMPTY))
        val scan = BukkitWorldScan(worlds, false, 64, TileEntityCounter(), clock)
        assertNull(scan.advance(worlds))
        assertEquals(0, checkNotNull(scan.advance(worlds)).single().loadedChunks)
        assertEquals(enumerationCost, now)
    }

    @Test
    fun `同名世界重建会丢弃进度，不再读取旧对象`() {
        val old = listOf(world("同名", 1..4))
        val scan = BukkitWorldScan(old, false, 2, TileEntityCounter(), clock)
        assertNull(scan.advance(old))
        val result = checkNotNull(scan.advance(listOf(world("同名", 5..5)))).single()
        assertEquals(listOf(1, 2, 5), reads)
        assertEquals(1, result.tileEntityCount)
    }

    @Test
    fun `重载和停用后到达的回调不能覆盖已发布结果或重启遍历`() {
        val worlds = listOf(world("世界", 1..4))
        collector.currentWorlds = { worlds }
        collector.sampleWorlds(worlds, false, false, 1)
        val first = jobs.single()
        collector.refreshBudget(1, false)
        assertFalse(first.cancelled)
        collector.refreshBudget(2, false)
        assertTrue(first.cancelled)
        collector.sampleWorlds(worlds, false, false, 2)
        val next = jobs.last()
        first.run()
        assertEquals(listOf(1, 1, 2), reads)
        collector.shutdown()
        next.run()
        collector.sampleWorlds(worlds, false, true, 2)
        assertTrue(next.cancelled)
        assertTrue(collector.collect().isEmpty())
        assertEquals(listOf(1, 1, 2), reads)
    }

    @Test
    fun `回退需要重扫时仍遵守每拍额度且不重复计数`() {
        var attempted = 0
        val reader = TileEntityCounter { _, predicate ->
            predicate.test(Any())
            ++attempted == 1
        }
        val batch = reader.Cursor(arrayOf(chunk(1), chunk(2), chunk(3)))
        repeat(5) {
            val before = attempted + reads.size
            assertEquals(1, batch.advance(1) { false })
            assertEquals(before + 1, attempted + reads.size)
        }
        assertTrue(batch.complete)
        assertEquals(3, batch.scanned)
        assertEquals(3, batch.count)
        assertEquals(listOf(1, 2, 3), reads)
    }

    @Test
    fun `调度器交还句柄前发生配置切换时取消旧句柄`() {
        val worlds = listOf(world("世界", 1..5))
        collector.currentWorlds = { worlds }
        collector.schedule = { run ->
            collector.refreshBudget(1, true)
            Job(run).also(jobs::add)
        }
        collector.sampleWorlds(worlds, false, false, 1)
        val old = jobs.single()
        assertTrue(old.cancelled)
        collector.sampleWorlds(worlds, false, true, 5)
        val published = collector.collect()
        assertEquals(emptyMap<String, Int>(), published.single().entitiesByType)
        old.run()
        assertSame(published, collector.collect())
        assertEquals(listOf(1, 1, 2, 3, 4, 5), reads)
    }

    @Test
    fun `调度失败释放进度，下一次可以完整采集`() {
        val worlds = listOf(world("世界", 1..3))
        collector.schedule = { error("未能提交续采") }
        assertThrows(IllegalStateException::class.java) { collector.sampleWorlds(worlds, false, false, 1) }
        assertTrue(collector.collect().isEmpty())
        collector.sampleWorlds(worlds, false, false, 3)
        assertEquals(3, collector.collect().single().tileEntityCount)
    }
}
