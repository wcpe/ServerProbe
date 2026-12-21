package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegionScheduler.TickTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** Folia 最差分段的归位规则与原生统计报告回归测试。 */
class FoliaWorstSegmentAdapterTest {

    @Test
    @DisplayName("服务端分段反置时，按样本数交换最差 5% 与 1% 分段")
    fun `当前服务端反置时按计数交换 worst5 与 worst1`() {
        val segment5 = segment(count = 1, average = 10.0)
        val segment1 = segment(count = 5, average = 20.0)

        val actual = FoliaWorstSegmentAdapter.normalize(segment5, segment1)

        assertSame(segment1, actual.worst5)
        assertSame(segment5, actual.worst1)
        assertEquals(20.0, actual.worst5.average())
        assertEquals(10.0, actual.worst1.average())
    }

    @Test
    @DisplayName("服务端分段顺序正确时，保留最差 5% 与 1% 分段")
    fun `正常布局时按计数保留 worst5 与 worst1`() {
        val segment5 = segment(count = 5, average = 20.0)
        val segment1 = segment(count = 1, average = 10.0)

        val actual = FoliaWorstSegmentAdapter.normalize(segment5, segment1)

        assertSame(segment5, actual.worst5)
        assertSame(segment1, actual.worst1)
        assertEquals(20.0, actual.worst5.average())
        assertEquals(10.0, actual.worst1.average())
    }

    @Test
    @DisplayName("两个分段样本数相同时，保留服务端访问器顺序")
    fun `计数相同时保留服务端访问器顺序`() {
        val segment5 = segment(count = 1, average = 20.0)
        val segment1 = segment(count = 1, average = 10.0)

        val actual = FoliaWorstSegmentAdapter.normalize(segment5, segment1)

        assertSame(segment5, actual.worst5)
        assertSame(segment1, actual.worst1)
        assertEquals(20.0, actual.worst5.average())
        assertEquals(10.0, actual.worst1.average())
    }

    @Test
    @DisplayName("原生 TickData 的 100 个固定样本归位后，最差 1% 比最差 5% 耗时更长、TPS 更低")
    fun normalizesNativeTickReport() {
        val nanosPerMilli = 1_000_000L
        val ticks = TickData(60_000L * nanosPerMilli)
        var start = 1_000L * nanosPerMilli
        var end = start

        fun addTicks(count: Int, intervalMs: Long, durationMs: Long) {
            repeat(count) {
                val previous = start
                start += intervalMs * nanosPerMilli
                end = start + durationMs * nanosPerMilli
                ticks.addDataFrom(TickTime(previous, start, start, 0L, end, 0L, false, true))
            }
        }

        addTicks(95, intervalMs = 50, durationMs = 5)
        addTicks(4, intervalMs = 100, durationMs = 20)
        addTicks(1, intervalMs = 200, durationMs = 40)
        val report = checkNotNull(ticks.generateTickReport(null, end))
        assertEquals(100, report.collectedTicks())

        val mspt = normalizeBothOrders(report.timePerTickData())
        assertEquals(24.0, mspt.worst5.average() / nanosPerMilli)
        assertEquals(40.0, mspt.worst1.average() / nanosPerMilli)

        // Folia 用段内样本数除以总间隔秒数计算 TPS，不取逐次 TPS 的算术平均。
        val tps = normalizeBothOrders(report.tpsData())
        assertEquals(5.0 / 0.6, tps.worst5.average(), 1e-9)
        assertEquals(5.0, tps.worst1.average(), 1e-9)
        assertTrue(tps.worst1.average() < tps.worst5.average())
    }

    private fun normalizeBothOrders(data: TickData.SegmentedAverage): FoliaWorstSegmentAdapter.WorstSegments {
        val first = data.segment5PercentWorst()
        val second = data.segment1PercentWorst()
        val actual = FoliaWorstSegmentAdapter.normalize(first, second)
        assertEquals(5, actual.worst5.count())
        assertEquals(1, actual.worst1.count())
        assertEquals(actual, FoliaWorstSegmentAdapter.normalize(second, first))
        return actual
    }

    private fun segment(count: Int, average: Double): TickData.SegmentData =
        TickData.SegmentData(count, average, average, average, average)
}
