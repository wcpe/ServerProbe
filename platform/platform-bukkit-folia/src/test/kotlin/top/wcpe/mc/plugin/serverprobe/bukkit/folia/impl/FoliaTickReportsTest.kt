package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegionScheduler.TickTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class FoliaTickReportsTest {
    @Test
    fun `快照与原生窗口同口径且不跟随下一次 tick 修改`() {
        val lock = Any()
        for (window in FoliaTickReports.Window.entries) {
            val duration = TimeUnit.MINUTES.toNanos(window.minutes)
            val original = TickData(duration)
            val copy = TickData(duration)
            val count = window.minutes.toInt() * 1_200 + 20
            repeat(count) { original.addDataFrom(tick(it)) }
            val inProgress = tick(count)
            val now = inProgress.tickEnd()
            val expected = original.generateTickReport(inProgress, now)
            val running = FoliaTickReports.snapshot(lock, original, copy) {
                assertTrue(Thread.holdsLock(lock))
                inProgress
            }
            assertEquals(expected, original.generateTickReport(inProgress, now))
            original.addDataFrom(tick(count + 1))
            assertEquals(expected, copy.generateTickReport(running, now))
        }
    }

    @Test
    fun `空窗口保持无样本`() {
        val copy = TickData(1L)
        val running = FoliaTickReports.snapshot(Any(), TickData(1L), copy) { null }
        assertNull(copy.generateTickReport(running, 1L))
    }

    private fun tick(i: Int): TickTime {
        val start = (i + 1) * 50_000_000L
        return TickTime(start - 50_000_000L, start, start, 0, start + 1_000_000L + i, 0, false, true)
    }
}
