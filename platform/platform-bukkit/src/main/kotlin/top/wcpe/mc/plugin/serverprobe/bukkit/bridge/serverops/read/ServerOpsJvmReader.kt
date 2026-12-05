package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import java.lang.management.ManagementFactory
import java.lang.management.MemoryPoolMXBean

/** JVM 运行时快照：堆/非堆、线程、GC、内存池、类加载。 */
internal object ServerOpsJvmReader {

    /** JVM 分区。 */
    fun snapshot(): Map<String, Any?> {
        val runtime = Runtime.getRuntime()
        val threads = ManagementFactory.getThreadMXBean()
        val classes = ManagementFactory.getClassLoadingMXBean()
        val os = ManagementFactory.getOperatingSystemMXBean()
        val deadlocks = runCatching { threads.findDeadlockedThreads()?.size ?: 0 }.getOrDefault(0)
        return linkedMapOf(
            "javaVersion" to System.getProperty("java.version").orEmpty(),
            "javaVendor" to System.getProperty("java.vendor").orEmpty(),
            "vmName" to System.getProperty("java.vm.name").orEmpty(),
            "os" to (os.name + " " + os.version + " " + os.arch),
            "availableProcessors" to os.availableProcessors,
            "systemLoadAverage" to os.systemLoadAverage,
            "heapUsedMb" to (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024,
            "heapCommittedMb" to runtime.totalMemory() / 1024 / 1024,
            "heapMaxMb" to runtime.maxMemory() / 1024 / 1024,
            "threads" to threads.threadCount,
            "peakThreads" to threads.peakThreadCount,
            "daemonThreads" to threads.daemonThreadCount,
            "deadlockedThreads" to deadlocks,
            "classesLoaded" to classes.loadedClassCount,
            "classesTotal" to classes.totalLoadedClassCount,
            "classesUnloaded" to classes.unloadedClassCount,
            "pools" to memoryPools(),
            "gc" to gcCollectors(),
        )
    }

    private fun memoryPools(): List<Map<String, Any?>> = runCatching {
        ManagementFactory.getMemoryPoolMXBeans().map { pool: MemoryPoolMXBean ->
            val usage = pool.usage
            linkedMapOf(
                "name" to pool.name,
                "type" to pool.type.name,
                "usedMb" to ((usage?.used ?: 0L) / 1024 / 1024),
                "maxMb" to ((usage?.max ?: -1L) / 1024 / 1024),
            )
        }
    }.getOrDefault(emptyList())

    private fun gcCollectors(): List<Map<String, Any?>> = runCatching {
        ManagementFactory.getGarbageCollectorMXBeans().map { gc ->
            linkedMapOf(
                "name" to gc.name,
                "count" to gc.collectionCount,
                "timeMs" to gc.collectionTime,
            )
        }
    }.getOrDefault(emptyList())
}
