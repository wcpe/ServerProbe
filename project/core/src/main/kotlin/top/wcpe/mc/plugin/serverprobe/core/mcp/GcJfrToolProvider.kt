package top.wcpe.mc.plugin.serverprobe.core.mcp

import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.Service
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicReference

/**
 * 按需读取 JVM 快照并管理显式请求的录制。
 *
 * 提供 `gc_events`（自上次调用以来的 GC 增量）、`gc_stats`（堆/内存池/GC 累计 + delta）、
 * JFR 启动、导出、停止与 JVM 侧实际录制清单。
 * - 差分窗口为请求驱动：core 保存上次样本，自上次调用起算。
 */
@Service
class GcJfrToolProvider(
    testArthasControl: ArthasControl? = null,
    testWorkspaceRegistry: McpArtifactWorkspaceRegistry? = null,
) : McpExtensionToolBase() {

    override val testArthasControl: ArthasControl? = testArthasControl
    override val testWorkspaceRegistry: McpArtifactWorkspaceRegistry? = testWorkspaceRegistry

    /** 生产 Arthas 控制器（IOC 注入；基类抽象属性 getter 委托）。 */
    @Inject
    lateinit var injectedArthasControl: ArthasControl

    override val arthasControlRegistry: ArthasControl get() = injectedArthasControl

    /** 生产工作区注册表（IOC 注入；基类抽象属性 getter 委托）。 */
    @Inject
    lateinit var injectedWorkspaceRegistry: McpArtifactWorkspaceRegistry

    override val workspaceRegistry: McpArtifactWorkspaceRegistry get() = injectedWorkspaceRegistry

    @Inject
    lateinit var mcpToolProviderRegistry: McpToolProviderRegistry

    private val lastSample = AtomicReference<List<GcSample>?>(null)

    /** 只使用本次启动任务返回的真实编号。外部录制可在任一时间启动或停止。 */
    private val lastStart = AtomicReference<String?>(null)

    @PostConstruct
    fun register() {
        mcpToolProviderRegistry.register(this)
    }

    override fun tools(): List<McpTool> = TOOLS + OnDemandJvmDiagnostics.tools

    override fun call(name: String, arguments: JsonObject?): Map<String, Any?> = when (name) {
        GC_EVENTS -> gcEvents()
        GC_STATS -> gcStats()
        JFR_START -> jfrCommand("start", arguments)
        JFR_STOP -> jfrCommand("stop", arguments)
        JFR_DUMP -> jfrCommand("dump", arguments)
        else -> OnDemandJvmDiagnostics.call(name, arguments)
    }

    /** 自上次调用以来的 GC 增量；heapAfterGcKb 仅当 lastGcInfo 可用时填充。 */
    private fun gcEvents(): Map<String, Any?> {
        val current = GcDiff.sample(ManagementFactory.getGarbageCollectorMXBeans())
        val previous = lastSample.getAndSet(current)
        val events = GcDiff.diff(current, previous).map { event ->
            linkedMapOf(
                "collector" to event.collector,
                "countDelta" to event.countDelta,
                "timeDeltaMs" to event.timeDeltaMs,
                "heapAfterGcKb" to event.heapAfterGcKb,
            )
        }
        return mapOf("events" to events)
    }

    /** 当前堆/非堆/内存池/GC 累计与增量。 */
    private fun gcStats(): Map<String, Any?> {
        val memory = ManagementFactory.getMemoryMXBean()
        val heap = memory.heapMemoryUsage
        val nonHeap = memory.nonHeapMemoryUsage
        val pools = ManagementFactory.getMemoryPoolMXBeans().map { pool ->
            val usage = pool.usage
            linkedMapOf(
                "name" to pool.name,
                "type" to pool.type.name,
                "usedKb" to usage.used / 1024,
                "committedKb" to usage.committed / 1024,
                "maxKb" to if (usage.max < 0) -1L else usage.max / 1024,
            )
        }
        val beans = ManagementFactory.getGarbageCollectorMXBeans()
        val current = GcDiff.sample(beans)
        val previous = lastSample.getAndSet(current)
        val diff = GcDiff.diff(current, previous)
        return linkedMapOf(
            "heapUsedKb" to heap.used / 1024,
            "heapCommittedKb" to heap.committed / 1024,
            "heapMaxKb" to if (heap.max < 0) -1L else heap.max / 1024,
            "nonHeapUsedKb" to nonHeap.used / 1024,
            "pools" to pools,
            "gcTotalCount" to current.sumOf { it.count },
            "gcTotalTimeMs" to current.sumOf { it.timeMs },
            "gcCountDelta" to diff.sumOf { it.countDelta },
            "gcTimeDeltaMs" to diff.sumOf { it.timeDeltaMs },
        )
    }

    private fun jfrCommand(operation: String, arguments: JsonObject?): Map<String, Any?> {
        val workspace = currentWorkspace()
            ?: return linkedMapOf("available" to false, "reason" to "当前未启用 MCP 工件工作区")
        val command = if (operation == "start") {
            val profile = arguments?.getString("settings")?.trim().orEmpty().ifEmpty { "default" }
            require(profile == "profile" || profile == "default") { "settings 只支持 default 或 profile" }
            val duration = arguments?.getRaw("durationSeconds")?.let {
                it.toString().toLongOrNull()?.takeIf { seconds -> seconds in 1L..MAX_DURATION }
                    ?: throw IllegalArgumentException("durationSeconds 必须为 1 至 3600 秒")
            }
            buildString {
                append("jfr start")
                if (profile == "profile") append(" --settings profile")
                if (duration != null) {
                    append(" --duration ").append(duration).append("s --filename ").append(destination(workspace, arguments))
                }
            }
        } else {
            val recording = recordingId(arguments)
            "jfr $operation --recording $recording --filename " + destination(workspace, arguments)
        }
        val task = arthas().submit(ArthasCommandRequest(command, timeoutMillis(arguments)))
        if (operation == "start") lastStart.set(task.taskId)
        return taskSnapshot(task)
    }

    private fun destination(workspace: McpArtifactWorkspace, arguments: JsonObject?): String {
        val name = arguments?.getString("artifactName")?.trim()?.takeIf(String::isNotBlank)
            ?: "jfr-${System.currentTimeMillis()}.jfr"
        val path = workspace.outputPath(name)
        require(!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "同名 JFR 工件已存在，请另选名称" }
        return arthasPath(path)
    }

    private fun recordingId(arguments: JsonObject?): Long {
        arguments?.getRaw("recordingId")?.let {
            return it.toString().toLongOrNull()?.takeIf { id -> id > 0 }
                ?: throw IllegalArgumentException("recordingId 必须为正整数")
        }
        val task = requireNotNull(lastStart.get()) { "请指定 recordingId，或先调用 jfr_start" }
        val controller = arthas()
        require(controller.status(task).state == ArthasTaskState.SUCCEEDED) { "最近的启动任务尚未成功，请核对任务状态" }
        val output = controller.output(task, 0)
        return STARTED.find(output.content.trimStart())?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("未取得启动结果中的实际录制编号，请核对后指定 recordingId")
    }

    private companion object {
        const val MAX_DURATION = 3600L
        val STARTED = Regex("^Started recording ([0-9]+)\\b", RegexOption.IGNORE_CASE)
        const val JFR_DUMP = "jfr_dump"
        val destinationFields = mapOf(
            "artifactName" to mapOf("type" to "string", "description" to "工件名，默认按时间生成"),
            "recordingId" to mapOf("type" to "integer", "description" to "录制编号，缺省从最近的成功启动任务中提取"),
        )

        const val GC_EVENTS = "gc_events"
        const val GC_STATS = "gc_stats"
        const val JFR_START = "jfr_start"
        const val JFR_STOP = "jfr_stop"

        val TOOLS = listOf(
            McpTool(GC_EVENTS, "返回自上次调用以来的 GC 事件增量（请求驱动差分窗口）",
                usageExample = "{}", workflow = "同步调用", outputFields = mapOf(
                    "events" to "GC 事件列表（collector/countDelta/timeDeltaMs/heapAfterGcKb）",
                )),
            McpTool(GC_STATS, "返回当前堆/非堆/内存池详情与 GC 累计 + 增量",
                usageExample = "{}", workflow = "同步调用", outputFields = mapOf(
                    "heapUsedKb" to "堆已用", "pools" to "内存池列表", "gcTotalCount" to "GC 累计次数",
                    "gcCountDelta" to "自上次增量", "gcTimeDeltaMs" to "自上次耗时增量",
                )),
            McpTool(JFR_START, "经内嵌 Arthas 启动 JFR，可选定时落盘",
                mapOf(
                    "settings" to mapOf("type" to "string", "description" to "default 或 profile"),
                    "durationSeconds" to mapOf("type" to "integer", "description" to "1–3600 秒，指定后自动停止并落盘"),
                    "artifactName" to destinationFields.getValue("artifactName"),
                ),
                usageExample = "{}", workflow = "异步：返回 taskId → arthas_task_status 轮询 → jfr_dump 或 jfr_stop",
                outputFields = mapOf("taskId" to "任务 ID", "state" to "任务状态", "message" to "状态说明")),
            McpTool(JFR_DUMP, "将运行中的 JFR 导出到工件区，保留原录制", destinationFields,
                usageExample = "{}", workflow = "异步：完成后用 artifact_read_binary 取回 JFR"),
            McpTool(JFR_STOP, "停止指定 JFR 并写入新工件", destinationFields,
                usageExample = "{}", workflow = "异步：返回 taskId → 完成后用 artifact_read_binary 取回 JFR",
                outputFields = mapOf("taskId" to "任务 ID", "state" to "任务状态", "message" to "状态说明")),
        )
    }
}
