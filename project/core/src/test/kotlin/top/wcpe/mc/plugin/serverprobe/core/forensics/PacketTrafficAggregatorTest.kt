package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection

/** 数据包速率、类型计数与脱敏 IP Top-N 聚合测试。 */
class PacketTrafficAggregatorTest {

    /** 一个采集窗口应按实际窗口长度换算双向字节和包速率。 */
    @Test
    fun `窗口快照换算双向速率与包类型计数`() {
        val aggregator = PacketTrafficAggregator(maxIpLabels = 2)
        aggregator.record(PacketDirection.INGRESS, "Login", 100, "203.0.113.77")
        aggregator.record(PacketDirection.EGRESS, "KeepAlive", 50, "203.0.113.77")

        val report = aggregator.snapshotAndReset(500)

        assertEquals(200, report.ingressBytesPerSecond)
        assertEquals(100, report.egressBytesPerSecond)
        assertEquals(2, report.ingressPacketsPerSecond)
        assertEquals(2, report.egressPacketsPerSecond)
        assertEquals(1, report.packetTypeCounts["Login"])
        assertEquals(2, report.maskedIpPacketCounts["203.0.113.0/24"])
    }

    @Test
    fun `高基数单窗保留所有类型并正确统计最后出现的热门前缀`() {
        val aggregator = PacketTrafficAggregator(maxIpLabels = 1)
        repeat(10_000) {
            aggregator.record(PacketDirection.INGRESS, "packet.$it", 1, "10.${it / 256}.${it % 256}.1")
        }
        aggregator.record(PacketDirection.INGRESS, "packet.9999", 1, "10.39.15.1")
        val report = aggregator.snapshotAndReset(1_000)
        assertEquals(10_000, report.packetTypeCounts.size)
        assertEquals(2L, report.packetTypeCounts["packet.9999"])
        assertEquals(10_001L, report.packetTypeCounts.values.sum())
        assertEquals(mapOf("10.39.15.0/24" to 2L, "other" to 9999L), report.maskedIpPacketCounts)
        assertEquals(emptyMap<String, Long>(), aggregator.snapshotAndReset(1_000).packetTypeCounts)
        aggregator.record(PacketDirection.INGRESS, "packet.9999", 1, "10.39.15.1")
        val next = aggregator.snapshotAndReset(1_000)
        assertEquals(mapOf("packet.9999" to 1L), next.packetTypeCounts)
        assertEquals(mapOf("10.39.15.0/24" to 1L), next.maskedIpPacketCounts)
    }

    @Test
    fun `空窗后不复用旧窗口的键对象`() {
        val aggregator = PacketTrafficAggregator()
        fun collect(host: Int): PacketTrafficReport {
            val type = String(charArrayOf('A'))
            aggregator.record(PacketDirection.INGRESS, type, 1, "203.0.113.$host")
            return aggregator.snapshotAndReset(1_000)
        }
        val first = collect(1)
        aggregator.snapshotAndReset(1_000)
        val next = collect(2)
        assertEquals(first, next)
        assertNotSame(first.maskedIpPacketCounts.keys.single(), next.maskedIpPacketCounts.keys.single())
        assertNotSame(first.packetTypeCounts.keys.single(), next.packetTypeCounts.keys.single())
    }

    @Test
    fun `窗口切换并发写入时类型前缀与速率始终属于同一窗口`() {
        val aggregator = PacketTrafficAggregator(maxIpLabels = 2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val ready = java.util.concurrent.CountDownLatch(4)
        try {
            val writers = List(4) { writer ->
                pool.submit {
                    ready.countDown()
                    ready.await()
                    repeat(5000) {
                        aggregator.record(PacketDirection.INGRESS, "packet.$writer", 3, "10.0.$writer.1")
                    }
                }
            }
            ready.await()
            var total = 0L
            do {
                val report = aggregator.snapshotAndReset(1_000)
                val count = report.ingressPacketsPerSecond
                assertEquals(count * 3, report.ingressBytesPerSecond)
                assertEquals(count, report.packetTypeCounts.values.sum())
                assertEquals(count, report.maskedIpPacketCounts.values.sum())
                total += count
            } while (writers.any { !it.isDone })
            writers.forEach { it.get() }
            total += aggregator.snapshotAndReset(1_000).ingressPacketsPerSecond
            assertEquals(20_000L, total)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `写入线程多于分槽时方向计数和前缀合并仍然精确`() {
        val traffic = PacketTrafficAggregator(maxIpLabels = 1)
        val workers = 16
        val start = java.util.concurrent.CyclicBarrier(workers)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(workers)
        try {
            val jobs = List(workers) { id ->
                pool.submit {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    repeat(2000) {
                        traffic.recordMasked(PacketDirection.INGRESS, "small", -1, "one")
                        traffic.recordMasked(PacketDirection.EGRESS, "large", 7, if (id % 2 == 0) "two" else null)
                    }
                }
            }
            jobs.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
            val report = traffic.snapshotAndReset(1000L)
            assertEquals(32000L, report.ingressPacketsPerSecond)
            assertEquals(32000L, report.egressPacketsPerSecond)
            assertEquals(0L, report.ingressBytesPerSecond)
            assertEquals(224000L, report.egressBytesPerSecond)
            assertEquals(mapOf("one" to 32000L, "other" to 16000L), report.maskedIpPacketCounts)
            assertEquals(mapOf("small" to 32000L, "large" to 32000L), report.packetTypeCounts)
            assertEquals(0L, traffic.snapshotAndReset(1000L).ingressPacketsPerSecond)
        } finally {
            pool.shutdownNow()
        }
    }

    /** 超出 Top-N 的脱敏前缀必须折叠到 other。 */
    @Test
    fun `超过TopN的IP前缀折叠为other`() {
        val aggregator = PacketTrafficAggregator(maxIpLabels = 1)
        aggregator.record(PacketDirection.INGRESS, "A", 1, "203.0.113.1")
        aggregator.record(PacketDirection.INGRESS, "A", 1, "203.0.113.2")
        aggregator.record(PacketDirection.INGRESS, "A", 1, "198.51.100.2")

        val report = aggregator.snapshotAndReset(1_000)

        assertEquals(2, report.maskedIpPacketCounts["203.0.113.0/24"])
        assertEquals(1, report.maskedIpPacketCounts["other"])
    }
}
