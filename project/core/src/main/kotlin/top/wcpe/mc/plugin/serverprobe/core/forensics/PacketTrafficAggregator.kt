package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.LockSupport

/** 网络线程可并发写入的包速率、类型与脱敏 IP 聚合器。 */
class PacketTrafficAggregator(private val maxIpLabels: Int = DEFAULT_MAX_IP_LABELS) {

    private val current = AtomicReference(Window())

    /** 没有连接上下文时使用；平台逐包路径直接传入连接建立时算好的脱敏前缀。 */
    fun record(direction: PacketDirection, packetType: String, length: Int, ip: String?) =
        recordMasked(direction, packetType, length, ip?.let(IpMasker::mask))

    /** 先登记写入，再复核窗口；若采集线程已切窗则退还登记并重试，不等待采集线程。 */
    internal fun recordMasked(direction: PacketDirection, packetType: String, length: Int, maskedIp: String?) {
        while (true) {
            val window = current.get()
            window.writers.incrementAndGet()
            try {
                if (current.get() === window) {
                    window.record(direction, packetType, length.coerceAtLeast(0), maskedIp)
                    return
                }
            } finally {
                window.writers.decrementAndGet()
            }
        }
    }

    /**
     * 旧窗口在采集线程等已登记的写入完成，所有维度一起结算；新包不受排序和回收影响。
     * 旧键随窗口释放，不在长期存活的映射上复位计数器，也不预先截断本窗口的排名候选。
     */
    fun snapshotAndReset(elapsedMillis: Long): PacketTrafficReport {
        val window = current.getAndSet(Window())
        while (window.writers.get() != 0) LockSupport.parkNanos(WRITER_CHECK_NANOS)
        val elapsed = elapsedMillis.coerceAtLeast(MIN_ELAPSED_MILLIS)
        return PacketTrafficReport(
            ingressBytesPerSecond = rate(window.ingressBytes.sum(), elapsed),
            egressBytesPerSecond = rate(window.egressBytes.sum(), elapsed),
            ingressPacketsPerSecond = rate(window.ingressPackets.sum(), elapsed),
            egressPacketsPerSecond = rate(window.egressPackets.sum(), elapsed),
            packetTypeCounts = window.packetTypes.mapValues { it.value.sum() },
            maskedIpPacketCounts = topIps(window.maskedIps.mapValues { it.value.sum() }),
        )
    }

    private class Window {
        val writers = AtomicInteger()
        val ingressBytes = LongAdder()
        val ingressPackets = LongAdder()
        val egressBytes = LongAdder()
        val egressPackets = LongAdder()
        val packetTypes = ConcurrentHashMap<String, LongAdder>()
        val maskedIps = ConcurrentHashMap<String, LongAdder>()

        fun record(direction: PacketDirection, packetType: String, length: Int, maskedIp: String?) {
            if (direction == PacketDirection.INGRESS) {
                ingressBytes.add(length.toLong())
                ingressPackets.increment()
            } else {
                egressBytes.add(length.toLong())
                egressPackets.increment()
            }
            packetTypes.getOrPut(packetType) { LongAdder() }.increment()
            maskedIp?.let { maskedIps.getOrPut(it) { LongAdder() }.increment() }
        }
    }

    /** 将超出标签上限的前缀合并为 other。 */
    private fun topIps(counts: Map<String, Long>): Map<String, Long> {
        val sorted = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
        val top = sorted.take(maxIpLabels.coerceAtLeast(0)).associate { it.key to it.value }.toMutableMap()
        val other = sorted.drop(maxIpLabels.coerceAtLeast(0)).sumOf { it.value }
        if (other > 0) top[OTHER_IP_LABEL] = other
        return top
    }

    /** 将窗口累计量换算为每秒速率。 */
    private fun rate(value: Long, elapsedMillis: Long): Long = value * MILLIS_PER_SECOND / elapsedMillis

    private companion object {
        private const val DEFAULT_MAX_IP_LABELS = 100
        private const val MIN_ELAPSED_MILLIS = 1L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val WRITER_CHECK_NANOS = 1_000L
        private const val OTHER_IP_LABEL = "other"
    }
}

/** 一个采集窗口内的网络聚合快照。 */
data class PacketTrafficReport(
    val ingressBytesPerSecond: Long,
    val egressBytesPerSecond: Long,
    val ingressPacketsPerSecond: Long,
    val egressPacketsPerSecond: Long,
    val packetTypeCounts: Map<String, Long>,
    val maskedIpPacketCounts: Map<String, Long>,
)
