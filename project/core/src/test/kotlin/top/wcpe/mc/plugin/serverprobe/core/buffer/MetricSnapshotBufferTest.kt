package top.wcpe.mc.plugin.serverprobe.core.buffer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.MetricSnapshot
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration

class MetricSnapshotBufferTest {
    @Test
    fun `容量热调整只丢弃超限的最旧记录并保持倒序`() {
        val buffer = MetricSnapshotBuffer()
        fun append(ts: Long) = buffer.record(MetricSnapshot.builder().timestampMs(ts).build())
        fun capacity(n: Int) {
            ProbeConfig.conf = testConfiguration(mapOf("history-capacity" to n))
        }
        try {
            capacity(3)
            (1L..4L).forEach(::append)
            assertEquals(listOf(4L, 3L, 2L), buffer.recent(9).map { it.timestampMs })
            capacity(2)
            append(5L)
            assertEquals(listOf(5L, 4L), buffer.recent(9).map { it.timestampMs })
            capacity(5)
            append(6L)
            assertEquals(listOf(6L, 5L, 4L), buffer.recent(9).map { it.timestampMs })
            assertEquals(listOf(6L, 5L), buffer.recentSince(5L).map { it.timestampMs })
            capacity(1)
            append(7L)
            assertEquals(listOf(7L), buffer.recent(9).map { it.timestampMs })
        } finally {
            ProbeConfig.conf = testConfiguration()
        }
    }
}
