package top.wcpe.mc.plugin.serverprobe.core.orchestrator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import taboolib.common.platform.service.PlatformExecutor

class ReloadableCollectorTaskTest {

    private class Job(val ticks: Long, val async: Boolean, val run: () -> Unit) : PlatformExecutor.PlatformTask {
        var cancellations = 0
        override fun cancel() {
            cancellations++
        }
    }

    @Test
    fun `配置初始关闭也能启用，重复重载和关闭不会额外注册或执行旧回调`() {
        var period: Long? = null
        var calls = 0
        val jobs = mutableListOf<Job>()
        val task = ReloadableCollectorTask("test.period", { period }, async = false) { calls++ }
        task.schedule = { ticks, async, run -> Job(ticks, async, run).also { jobs.add(it) } }
        try {
            task.start()
            assertFalse(task.isRunning())
            assertTrue(jobs.isEmpty())
            period = 50L
            task.reconfigure()
            task.start()
            task.reconfigure()
            assertFalse(jobs.single().async)
            jobs.single().run()
            period = 100L
            task.reconfigure()
            assertEquals(listOf(50L, 100L), jobs.map { it.ticks })
            jobs.first().run()
            jobs.last().run()
            assertEquals(2, calls)
            period = null
            task.reconfigure()
            assertFalse(task.isRunning())
            jobs.last().run()
            assertEquals(2, calls)
            assertEquals(listOf(1, 1), jobs.map { it.cancellations })
            task.cancel()
            period = 50L
            task.reconfigure()
            assertEquals(2, jobs.size)
        } finally {
            task.cancel()
        }
    }

    @Test
    fun `提交失败保留旧周期，后续重排不会与在途任务并行`() {
        var period = 100L
        var calls = 0
        val jobs = mutableListOf<Job>()
        lateinit var task: ReloadableCollectorTask
        task = ReloadableCollectorTask("test.retry", { period }) {
            calls++
            if (calls == 1) {
                period = 200L
                task.reconfigure()
                jobs.last().run()
            }
        }
        task.schedule = { ticks, async, run ->
            check(ticks != 300L)
            Job(ticks, async, run).also { jobs.add(it) }
        }
        try {
            task.start()
            period = 300L
            assertThrows(IllegalStateException::class.java) { task.reconfigure() }
            assertEquals(0, jobs.single().cancellations)
            jobs.single().run()
            assertEquals(1, calls)
            jobs.last().run()
            assertEquals(2, calls)
            assertTrue(jobs.all { it.async })
        } finally {
            task.cancel()
        }
        assertEquals(listOf(1, 1), jobs.map { it.cancellations })
    }
}
