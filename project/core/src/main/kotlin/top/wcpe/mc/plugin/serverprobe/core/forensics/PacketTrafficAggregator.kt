package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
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
        val slot = Thread.currentThread().id.toInt() and (STRIPES - 1)
        val bytes = length.coerceAtLeast(0)
        while (true) {
            val window = current.get()
            val stripe = window.tryAcquire(slot)
            if (stripe == null) window.writers.incrementAndGet()
            try {
                if (current.get() !== window) continue
                if (stripe == null) window.record(direction, packetType, bytes, maskedIp)
                else stripe.record(direction, packetType, bytes, maskedIp)
                return
            } finally {
                if (stripe == null) window.writers.decrementAndGet()
                else stripe.busy.lazySet(false)
            }
        }
    }

    /**
     * 旧窗口在采集线程等已登记的写入完成，所有维度一起结算；新包不受排序和回收影响。
     * 旧键随窗口释放，不在长期存活的映射上复位计数器，也不预先截断本窗口的排名候选。
     */
    fun snapshotAndReset(elapsedMillis: Long): PacketTrafficReport {
        val window = current.getAndSet(Window())
        window.mergeStripes()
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

    private class Count(var value: Long = 0)

    /** 只有持有 busy 的线程能修改普通计数。窗口被替换后交给采集线程合并。 */
    private class Stripe {
        val busy = AtomicBoolean()
        var ingressBytes = 0L
        var ingressPackets = 0L
        var egressBytes = 0L
        var egressPackets = 0L
        val packetTypes = HashMap<String, Count>()
        val maskedIps = HashMap<String, Count>()

        fun record(direction: PacketDirection, packetType: String, length: Int, maskedIp: String?) {
            if (direction == PacketDirection.INGRESS) {
                ingressBytes += length
                ingressPackets++
            } else {
                egressBytes += length
                egressPackets++
            }
            packetTypes.getOrPut(packetType) { Count() }.value++
            if (maskedIp != null) maskedIps.getOrPut(maskedIp) { Count() }.value++
        }
    }

    private class Window {
        private val stripes = AtomicReferenceArray<Stripe>(STRIPES)
        val writers = AtomicInteger()
        val ingressBytes = LongAdder()
        val ingressPackets = LongAdder()
        val egressBytes = LongAdder()
        val egressPackets = LongAdder()
        val packetTypes = ConcurrentHashMap<String, LongAdder>()
        val maskedIps = ConcurrentHashMap<String, LongAdder>()

        /** 不占用网络线程等待同槽写入，竞争时直接走共享计数器。空窗不创建分槽映射。 */
        fun tryAcquire(slot: Int): Stripe? {
            val stripe = stripes.get(slot) ?: Stripe().also {
                if (!stripes.compareAndSet(slot, null, it)) return null
            }
            return stripe.takeIf { it.busy.compareAndSet(false, true) }
        }

        /** 切窗前已经登记的写入必须完成。此后登记的线程复核窗口时会重试，不再修改旧计数。 */
        fun mergeStripes() {
            while (writers.get() != 0) LockSupport.parkNanos(WRITER_CHECK_NANOS)
            for (index in 0 until STRIPES) {
                val stripe = stripes.get(index) ?: continue
                while (stripe.busy.get()) LockSupport.parkNanos(WRITER_CHECK_NANOS)
                ingressBytes.add(stripe.ingressBytes)
                ingressPackets.add(stripe.ingressPackets)
                egressBytes.add(stripe.egressBytes)
                egressPackets.add(stripe.egressPackets)
                for ((key, count) in stripe.packetTypes) packetTypes.getOrPut(key) { LongAdder() }.add(count.value)
                for ((key, count) in stripe.maskedIps) maskedIps.getOrPut(key) { LongAdder() }.add(count.value)
            }
        }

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
        private const val STRIPES = 8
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
