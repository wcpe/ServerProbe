package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Folia 全局 tick 采样器的纯逻辑契约测试。
 *
 * 不装载真实 Folia 或 API 服务端类型，直接验证采样器使用的有限值转换与 LinkageError 熔断器。
 */
class FoliaGlobalTickSamplerTest {

    @Test
    fun `空值采样不触发熔断且每次继续读取`() {
        var calls = 0
        val circuit = FoliaGlobalTickCircuit<String?>(
            read = {
                calls++
                null
            },
            empty = { "空样本" },
            onLinkageError = {},
        )

        assertNull(circuit.sample())
        assertNull(circuit.sample())
        assertEquals(2, calls)
    }

    @Test
    fun `LinkageError 只触发一次熔断并返回空样本`() {
        var calls = 0
        var warnings = 0
        val circuit = FoliaGlobalTickCircuit(
            read = {
                calls++
                throw LinkageError("模拟服务端成员漂移")
            },
            empty = { "空样本" },
            onLinkageError = { warnings++ },
        )

        assertEquals("空样本", circuit.sample())
        assertEquals("空样本", circuit.sample())
        assertEquals(1, calls, "熔断后不应再次读取服务端句柄")
        assertEquals(1, warnings, "链路错误只应告警一次")
    }

    @Test
    fun `并发 LinkageError 只告警一次且熔断后不再读取`() {
        val workerCount = 8
        val allEntered = CountDownLatch(workerCount)
        val readCalls = AtomicInteger()
        val warnings = AtomicInteger()
        val circuit = FoliaGlobalTickCircuit(
            read = {
                readCalls.incrementAndGet()
                allEntered.countDown()
                check(allEntered.await(5, TimeUnit.SECONDS)) { "并发采样线程未全部进入读取函数" }
                throw LinkageError("模拟并发服务端成员漂移")
            },
            empty = { "空样本" },
            onLinkageError = { warnings.incrementAndGet() },
        )
        val workers = (0 until workerCount).map {
            Thread { circuit.sample() }
        }

        workers.forEach(Thread::start)
        workers.forEach { it.join(5_000L) }

        workers.forEach { worker ->
            assertFalse(worker.isAlive, "并发采样线程未退出")
        }
        assertEquals(workerCount, readCalls.get(), "在途调用允许同时读取服务端")
        assertEquals(1, warnings.get(), "并发链路错误只能告警一次")

        repeat(3) {
            assertEquals("空样本", circuit.sample())
        }
        assertEquals(workerCount, readCalls.get(), "熔断后的后续调用不得再次读取")
    }

    @Test
    fun `TPS 空值与非有限值被过滤`() {
        assertNull(FoliaGlobalTickSampleMath.finiteOrNull(null))
        assertNull(FoliaGlobalTickSampleMath.finiteOrNull(Double.NaN))
        assertNull(FoliaGlobalTickSampleMath.finiteOrNull(Double.POSITIVE_INFINITY))
        assertNull(FoliaGlobalTickSampleMath.finiteOrNull(Double.NEGATIVE_INFINITY))
        assertEquals(19.5, FoliaGlobalTickSampleMath.finiteOrNull(19.5))
    }

    @Test
    fun `MSPT 纳秒换算后的空值与非有限值被过滤`() {
        assertNull(FoliaGlobalTickSampleMath.msptMillisOrNull(null))
        assertNull(FoliaGlobalTickSampleMath.msptMillisOrNull(Double.NaN))
        assertNull(FoliaGlobalTickSampleMath.msptMillisOrNull(Double.POSITIVE_INFINITY))
        assertNull(FoliaGlobalTickSampleMath.msptMillisOrNull(Double.NEGATIVE_INFINITY))
        assertEquals(20.0, FoliaGlobalTickSampleMath.msptMillisOrNull(20_000_000.0))
    }
}

