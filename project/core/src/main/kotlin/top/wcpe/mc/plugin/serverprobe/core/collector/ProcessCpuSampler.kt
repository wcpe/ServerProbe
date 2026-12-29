package top.wcpe.mc.plugin.serverprobe.core.collector

import top.wcpe.mc.plugin.serverprobe.core.jmx.JmxSupport

/** 按单调时间差计算进程占用核数。JVM 的 availableProcessors 可能被容器配额截断，宿主容量由节点提供。 */
internal class ProcessCpuSampler(
    private val readCpu: () -> Long? = JmxSupport::processCpuTimeNanos,
    private val clock: () -> Long = System::nanoTime,
) {
    private var previousCpu: Long? = null
    private var previousTime = 0L

    /** 每次采集只读计数器，不等待下一拍。缺测、回退或首拍时仅重建基线。 */
    @Synchronized
    fun sample(): Double? {
        val cpu = readCpu()
        val now = clock()
        val last = previousCpu
        val elapsed = now - previousTime
        previousCpu = cpu
        previousTime = now
        if (cpu == null || last == null) return null
        if (cpu < last || elapsed <= 0) return null
        return (cpu - last).toDouble() / elapsed
    }
}
