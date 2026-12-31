package top.wcpe.mc.plugin.serverprobe.core.mcp

import com.sun.management.HotSpotDiagnosticMXBean
import com.sun.management.ThreadMXBean
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import javax.management.ObjectName

/** 只在诊断请求线程读取，不注册周期任务、改变 JVM 开关或接受任意诊断命令。 */
internal object OnDemandJvmDiagnostics {
    private val flags = listOf(
        "InitialHeapSize", "MaxHeapSize", "MinHeapSize", "MaxMetaspaceSize", "MaxDirectMemorySize",
        "UseG1GC", "UseParallelGC", "UseSerialGC", "UseZGC", "UseShenandoahGC", "MaxGCPauseMillis",
        "G1HeapRegionSize", "ConcGCThreads", "ParallelGCThreads", "ActiveProcessorCount",
        "CICompilerCount", "TieredCompilation", "TieredStopAtLevel", "NativeMemoryTracking",
    )

    val tools = listOf(
        McpTool("gc_snapshot", "读取各收集器累计值和最近一次回收，不推进 gc_stats / gc_events 的差分窗口"),
        McpTool("jvm_flags", "读取堆、GC、JIT 等白名单 VM 选项的实际值和来源，不返回系统属性或完整启动命令"),
        McpTool("jvm_memory", "读取 NMT 汇总、直接内存和代码缓存。NMT 未启用时只说明缺失原因"),
        McpTool("thread_allocations", "读取存活线程累计分配字节，不抓栈、不修改计数开关。按启动时间和线程 ID 对两次结果取差",
            mapOf("limit" to mapOf("type" to "integer", "description" to "最多返回的线程数，默认 30，范围 1–256"))),
        McpTool("jfr_recordings", "从 JVM 读取全部活动 JFR 录制，包含启动参数和其他工具创建的录制，不触发初始化"),
    )

    fun call(name: String, arguments: JsonObject?): Map<String, Any?> = when (name) {
        "gc_snapshot" -> gcSnapshot()
        "jvm_flags" -> vmFlags()
        "jvm_memory" -> memory()
        "thread_allocations" -> allocations(arguments)
        "jfr_recordings" -> JfrInventory.read()
        else -> throw IllegalArgumentException("未找到 MCP 工具")
    }

    private fun gcSnapshot(): Map<String, Any?> = mapOf(
        "timestampMs" to System.currentTimeMillis(),
        "startTimeMs" to ManagementFactory.getRuntimeMXBean().startTime,
        "collectors" to GcDiff.sample(ManagementFactory.getGarbageCollectorMXBeans()).map { sample ->
            mapOf(
                "name" to sample.collector, "count" to sample.count, "timeMs" to sample.timeMs,
                "lastGcId" to sample.lastGcId, "lastGcStartUptimeMs" to sample.lastGcStartMs,
                "lastGcDurationMs" to sample.lastGcDurationMs, "heapAfterGcKb" to sample.heapAfterGcKb,
            )
        },
    )

    private fun vmFlags(): Map<String, Any?> {
        val bean = runCatching { ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java) }.getOrNull()
            ?: return unavailable("当前 JVM 不支持 HotSpot 选项")
        val current = flags.mapNotNull { key ->
            runCatching { bean.getVMOption(key) }.getOrNull()?.let {
                mapOf("name" to key, "value" to it.value, "origin" to it.origin.name)
            }
        }
        return mapOf("available" to true, "options" to current)
    }

    private fun memory(): Map<String, Any?> {
        val buffers = ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean::class.java)
        val nmt = runCatching {
            ManagementFactory.getPlatformMBeanServer().invoke(
                ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
                arrayOf<Any>(arrayOf("summary", "scale=KB")), arrayOf(Array<String>::class.java.name),
            ) as String
        }.getOrNull()
        val summary = nmt?.takeIf { it.contains("Total: reserved=") }
        return mapOf(
            "buffers" to buffers.map {
                mapOf("name" to it.name, "count" to it.count, "usedBytes" to it.memoryUsed, "capacityBytes" to it.totalCapacity)
            },
            "nonHeapPools" to ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.NON_HEAP }.map {
                val usage = it.usage
                mapOf("name" to it.name, "usedBytes" to usage?.used, "committedBytes" to usage?.committed, "maxBytes" to usage?.max)
            },
            "compilationTimeMs" to ManagementFactory.getCompilationMXBean()
                ?.takeIf { it.isCompilationTimeMonitoringSupported }?.totalCompilationTime,
            "nmtAvailable" to (summary != null),
            "nmtSummary" to summary?.take(MAX_NMT_CHARS),
            "nmtTruncated" to ((summary?.length ?: 0) > MAX_NMT_CHARS),
            "nmtReason" to if (summary == null) "NMT 未启用或 JVM 不支持，不能从进程 RSS 推算" else null,
        )
    }

    private fun allocations(args: JsonObject?): Map<String, Any?> {
        val limit = args?.getInt("limit", DEFAULT_LIMIT) ?: DEFAULT_LIMIT
        require(limit in 1..MAX_LIMIT) { "limit 必须在 1–256 之间" }
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
            ?: return unavailable("当前 JVM 不支持线程分配计数")
        if (!bean.isThreadAllocatedMemorySupported || !bean.isThreadAllocatedMemoryEnabled) {
            return unavailable("当前 JVM 未启用线程分配计数")
        }
        val ids = bean.allThreadIds
        val bytes = bean.getThreadAllocatedBytes(ids)
        val live = ids.indices.filter { bytes[it] >= 0 }.sortedByDescending { bytes[it] }
        val selected = live.take(limit)
        // 只给入选线程读名称，深度为 0，线程在两次读取间退出时保留此前的计数。
        val details = bean.getThreadInfo(selected.map { ids[it] }.toLongArray(), 0)
        return mapOf(
            "available" to true, "timestampMs" to System.currentTimeMillis(),
            "startTimeMs" to ManagementFactory.getRuntimeMXBean().startTime,
            "observedThreads" to live.size, "truncated" to (live.size > limit),
            "liveAllocatedBytes" to live.sumOf { bytes[it] },
            "threads" to selected.mapIndexed { pos, index ->
                mapOf("threadId" to ids[index], "name" to details[pos]?.threadName, "allocatedBytes" to bytes[index])
            },
        )
    }

    private fun unavailable(reason: String) = mapOf("available" to false, "reason" to reason)

    private const val DEFAULT_LIMIT = 30
    private const val MAX_LIMIT = 256
    private const val MAX_NMT_CHARS = 32 * 1024
}

/** 编译目标为 Java 8。只在主动查询时链接 JDK 11+ 的公开录制 API，不读取目的路径。 */
internal object JfrInventory {
    fun read(): Map<String, Any?> = runCatching {
        val api = Class.forName("jdk.jfr.FlightRecorder")
        val initialized = api.getMethod("isInitialized").invoke(null) == true
        val records = if (initialized) {
            val recorder = api.getMethod("getFlightRecorder").invoke(null)
            val native = api.getMethod("getRecordings").invoke(recorder) as List<*>
            val recording = Class.forName("jdk.jfr.Recording")
            native.filterNotNull().map { item ->
                mapOf(
                    "recordingId" to recording.getMethod("getId").invoke(item),
                    "state" to recording.getMethod("getState").invoke(item).toString(),
                    "startTimeMs" to (recording.getMethod("getStartTime").invoke(item) as? java.time.Instant)?.toEpochMilli(),
                    "sizeBytes" to recording.getMethod("getSize").invoke(item),
                    "maxSizeBytes" to recording.getMethod("getMaxSize").invoke(item),
                )
            }
        } else emptyList()
        mapOf("available" to true, "initialized" to initialized, "recordings" to records)
    }.getOrElse { mapOf("available" to false, "reason" to "当前运行时未提供可用的 JFR API") }
}
