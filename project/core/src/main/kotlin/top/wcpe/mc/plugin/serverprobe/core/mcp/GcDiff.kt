package top.wcpe.mc.plugin.serverprobe.core.mcp

import java.lang.management.GarbageCollectorMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.lang.management.MemoryUsage

/** 一次 GC 采集样本（单调计数与耗时，可含 lastGcInfo 的堆使用）。 */
data class GcSample(
    val collector: String,
    val count: Long,
    val timeMs: Long,
    val heapAfterGcKb: Long?,
    val lastGcId: Long? = null,
    val lastGcStartMs: Long? = null,
    val lastGcDurationMs: Long? = null,
)

/** 两个样本的差分事件。 */
data class GcEvent(
    val collector: String,
    val countDelta: Long,
    val timeDeltaMs: Long,
    val heapAfterGcKb: Long?,
)

/** GC 单调计数两点差分的纯函数；并发回退时钳制归零，不抛异常。 */
object GcDiff {

    /** JDK 9+ 通过导出接口读取，避免访问未导出的 HotSpot 实现类。 */
    fun sample(beans: List<GarbageCollectorMXBean>): List<GcSample> {
        val heapPools = ManagementFactory.getMemoryPoolMXBeans()
            .filter { it.type == MemoryType.HEAP }.map { it.name }.toSet()
        return beans.map { bean ->
            val info = runCatching { (bean as? com.sun.management.GarbageCollectorMXBean)?.lastGcInfo }.getOrNull()
            GcSample(
                collector = bean.name,
                count = bean.collectionCount,
                timeMs = bean.collectionTime,
                heapAfterGcKb = if (info != null) {
                    heapAfterGcKb(info.memoryUsageAfterGc, heapPools)
                } else if (bean !is com.sun.management.GarbageCollectorMXBean) {
                    customHeap(bean, heapPools)
                } else null,
                lastGcId = info?.id,
                lastGcStartMs = info?.startTime,
                lastGcDurationMs = info?.duration,
            )
        }
    }

    /** 首个池可能是元空间。只汇总堆池，池缺失时避免把部分值当作总量。 */
    internal fun heapAfterGcKb(usage: Map<String, MemoryUsage>, heapPools: Set<String>): Long? {
        if (heapPools.isEmpty() || !usage.keys.containsAll(heapPools)) return null
        return heapPools.sumOf { usage.getValue(it).used } / 1024L
    }

    /** 兼容非 HotSpot 的扩展收集器。没有可识别的堆池时只接受明确标注为 Heap 的汇总。 */
    private fun customHeap(bean: GarbageCollectorMXBean, pools: Set<String>): Long? = runCatching {
        val info = bean.javaClass.getMethod("getLastGcInfo").invoke(bean) ?: return null
        val after = info.javaClass.getMethod("getMemoryUsageAfterGc").invoke(info) as Map<*, *>
        val usages = pools.mapNotNull { key -> (after[key] as? MemoryUsage)?.let { key to it } }.toMap()
        heapAfterGcKb(usages, pools) ?: (after["Heap"] as? MemoryUsage)?.used?.div(1024L)
    }.getOrNull()

    /** 计算差分事件；previous 为 null（首采）时 delta 全零。计数/耗时回退（并发采样）时该收集器整体钳制归零。 */
    fun diff(after: List<GcSample>, previous: List<GcSample>?): List<GcEvent> {
        val baseline = previous?.associateBy { it.collector }.orEmpty()
        return after.map { sample ->
            val before = baseline[sample.collector]
            if (before == null) {
                GcEvent(sample.collector, 0L, 0L, sample.heapAfterGcKb)
            } else {
                val countDelta = (sample.count - before.count).coerceAtLeast(0L)
                val timeDeltaMs = if (sample.count < before.count) 0L
                else (sample.timeMs - before.timeMs).coerceAtLeast(0L)
                GcEvent(sample.collector, countDelta, timeDeltaMs, sample.heapAfterGcKb)
            }
        }
    }
}
