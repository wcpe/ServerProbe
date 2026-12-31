package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import top.wcpe.mc.plugin.serverprobe.api.ServerProbeAPI
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import java.lang.management.ManagementFactory
import java.lang.management.MemoryPoolMXBean

/** JVM 运行时快照：堆/非堆、线程、GC、内存池、类加载。 */
internal object ServerOpsJvmReader {

    /** JVM 分区。 */
    fun snapshot(): JvmSnapshot {
        val runtime = Runtime.getRuntime()
        val threads = ManagementFactory.getThreadMXBean()
        val classes = ManagementFactory.getClassLoadingMXBean()
        val os = ManagementFactory.getOperatingSystemMXBean()
        // 面板可频繁读取，沿用异步采集结果，避免从游戏线程另外请求安全点。
        val deadlocks = if (ProbeConfig.deadlockEnabled()) {
            ServerProbeAPI.read().latestSnapshot()?.jvm?.deadlockedThreadCount ?: -1
        } else {
            -1
        }
        return JvmSnapshot(
            javaVersion = System.getProperty("java.version").orEmpty(),
            javaVendor = System.getProperty("java.vendor").orEmpty(),
            vmName = System.getProperty("java.vm.name").orEmpty(),
            os = os.name + " " + os.version + " " + os.arch,
            availableProcessors = os.availableProcessors,
            systemLoadAverage = os.systemLoadAverage,
            heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024,
            heapCommittedMb = runtime.totalMemory() / 1024 / 1024,
            heapMaxMb = runtime.maxMemory() / 1024 / 1024,
            threads = threads.threadCount,
            peakThreads = threads.peakThreadCount,
            daemonThreads = threads.daemonThreadCount,
            deadlockedThreads = deadlocks,
            classesLoaded = classes.loadedClassCount,
            classesTotal = classes.totalLoadedClassCount,
            classesUnloaded = classes.unloadedClassCount,
            pools = memoryPools(),
            gc = gcCollectors(),
        )
    }

    private fun memoryPools(): List<MemoryPoolInfo> = runCatching {
        ManagementFactory.getMemoryPoolMXBeans().map { pool: MemoryPoolMXBean ->
            val usage = pool.usage
            MemoryPoolInfo(
                name = pool.name,
                type = pool.type.name,
                usedMb = (usage?.used ?: 0L) / 1024 / 1024,
                maxMb = (usage?.max ?: -1L) / 1024 / 1024,
            )
        }
    }.getOrDefault(emptyList())

    private fun gcCollectors(): List<GcCollectorInfo> = runCatching {
        ManagementFactory.getGarbageCollectorMXBeans().map { gc ->
            GcCollectorInfo(
                name = gc.name,
                count = gc.collectionCount,
                timeMs = gc.collectionTime,
            )
        }
    }.getOrDefault(emptyList())
}

/*
 * 返回结构强类型化（替代原先的 `linkedMapOf` 拼装）：
 * 字段名与线上 JSON 键逐字一致，序列化字节不变；键集合编译期固定，按强类型规范必须 data class。
 */

/** JVM 快照（`state` 的 `jvm` 分区）。 */
internal data class JvmSnapshot(
    val javaVersion: String,
    val javaVendor: String,
    val vmName: String,
    val os: String,
    val availableProcessors: Int,
    val systemLoadAverage: Double,
    val heapUsedMb: Long,
    val heapCommittedMb: Long,
    val heapMaxMb: Long,
    val threads: Int,
    val peakThreads: Int,
    val daemonThreads: Int,
    val deadlockedThreads: Int,
    val classesLoaded: Int,
    val classesTotal: Long,
    val classesUnloaded: Long,
    val pools: List<MemoryPoolInfo>,
    val gc: List<GcCollectorInfo>,
)

/** 单个内存池的使用量。 */
internal data class MemoryPoolInfo(
    val name: String,
    val type: String,
    val usedMb: Long,
    val maxMb: Long,
)

/** 单个 GC 收集器的累计统计。 */
internal data class GcCollectorInfo(
    val name: String,
    val count: Long,
    val timeMs: Long,
)
