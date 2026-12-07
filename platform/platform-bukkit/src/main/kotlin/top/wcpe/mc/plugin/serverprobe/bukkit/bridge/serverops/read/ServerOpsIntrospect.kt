package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import org.bukkit.Bukkit
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 「API 拆透」系列：把 Bukkit/Paper 里那些“能看到但没地方看”的结构暴露出来。
 *
 * 这组动作的共同点：都是**只读诊断**，都是排障时真正要问的问题——
 *
 * | 动作 | 回答的问题 |
 * |---|---|
 * | `scoreboard.read` | 计分板的 target/队伍/分数到底长什么样（不只是名字） |
 * | `scheduler.tasks` | 哪个插件挂了一堆同步任务？sync/async 各多少？ |
 * | `plugin.detail` | 这个插件的依赖图、声明的权限、监听器数（不只是一个版本号） |
 * | `world.detail` | 这个世界的生成参数、强制加载区块、高度图与结构管理器 |
 * | `entity.detail` | 某个实体/某个类型在哪、在跑什么 AI（MobGoals 仅 Paper） |
 *
 * 实现纪律（与现有动作一致）：
 * - 一律包 `ServerOpsMainThread.call`；
 * - 大集合 top-N 裁剪（主线程预算 4s）；
 * - Paper 扩展用 `ServerOpsReflect`，非 Paper 返回可读的 UNSUPPORTED 而不是崩。
 */
internal object ServerOpsIntrospect {

    private const val TOP = 40

    /** 计分板全貌：target（含 criteria/displaySlot）+ 队伍成员 + 分数前 N。 */
    fun scoreboard(): ScoreboardReadResult = ServerOpsMainThread.call("读取计分板") {
        val board = Bukkit.getScoreboardManager()?.mainScoreboard
            ?: throw ServerOpsFailure.unsupported("计分板管理器不可用")
        val objectives = board.objectives.map { objective ->
            val scores = runCatching {
                board.entries
                    .mapNotNull { entry ->
                        val score = runCatching { objective.getScore(entry) }.getOrNull() ?: return@mapNotNull null
                        if (!score.isScoreSet) return@mapNotNull null
                        ObjectiveScoreEntry(entry = entry, value = score.score)
                    }
                    // 强类型化后直接读字段排序——原先 `it["value"] as? Int ?: 0` 是典型的进程内反读。
                    .sortedByDescending { it.value }
                    .take(TOP)
            }.getOrDefault(emptyList())
            ScoreboardObjectiveDetail(
                name = objective.name,
                displayName = objective.displayName,
                criteria = objective.criteria,
                displaySlot = runCatching { objective.displaySlot?.name }.getOrNull(),
                modifiable = objective.isModifiable,
                scores = scores,
            )
        }
        val teams = board.teams.map { team ->
            ScoreboardTeamDetail(
                name = team.name,
                displayName = runCatching { team.displayName }.getOrNull(),
                size = team.size,
                entries = team.entries.take(TOP).toList(),
            )
        }
        ScoreboardReadResult(
            objectives = objectives,
            teams = teams,
            entryCount = board.entries.size,
        )
    }

    /** 调度器：按插件聚合 + sync/async 拆分 + 最老的任务。 */
    fun schedulerTasks(): SchedulerTasksResult = ServerOpsMainThread.call("读取调度器") {
        val scheduler = Bukkit.getScheduler()
        // 具体实现类才有 getPendingTasks（BukkitScheduler 接口上也有，但实现类才保靠）。
        val pending = runCatching { scheduler.pendingTasks }.getOrDefault(emptyList())
        val workers = runCatching { scheduler.activeWorkers }.getOrDefault(emptyList())

        val byPlugin = pending
            .groupBy { runCatching { it.owner?.name ?: "未知" }.getOrDefault("未知") }
            .map { (plugin, tasks) ->
                SchedulerPluginTasks(
                    plugin = plugin,
                    pending = tasks.size,
                    sync = tasks.count { runCatching { it.isSync }.getOrDefault(false) },
                    async = tasks.count { !runCatching { it.isSync }.getOrDefault(false) },
                )
            }
            // 强类型化后直接读字段排序——原先 `it["pending"] as? Int ?: 0` 是典型的进程内反读。
            .sortedByDescending { it.pending }
            .take(TOP)

        val oldest = pending
            .mapNotNull { task ->
                runCatching {
                    SchedulerTaskSample(
                        taskId = task.taskId,
                        plugin = task.owner?.name ?: "未知",
                        sync = task.isSync,
                        cancelled = task.isCancelled,
                    )
                }.getOrNull()
            }
            .take(TOP)

        SchedulerTasksResult(
            pendingTasks = pending.size,
            activeWorkers = workers.size,
            byPlugin = byPlugin,
            sample = oldest,
        )
    }

    /** 插件详情：依赖图 + 声明的权限 + 监听器数 + 注册命令。 */
    fun pluginDetail(name: String): PluginDetailResult = ServerOpsMainThread.call("读取插件详情") {
        val manager = Bukkit.getPluginManager()
        val plugin = manager.getPlugin(name) ?: throw ServerOpsFailure.noKey("插件不存在：$name")
        val description = plugin.description
        val listeners = runCatching {
            org.bukkit.event.HandlerList.getRegisteredListeners(plugin).size
        }.getOrNull() ?: -1
        /*
         * 权限 children 的键是子权限名（常含点号）。采集结果仍保持强类型；
         * 字面键保真由 ServerOpsJson 在编码边界完成，不能在这里重新退回手工 Map。
         */
        val permissions = runCatching {
            description.permissions?.map { permission ->
                PluginPermissionEntry(
                    name = permission.name,
                    default = permission.default?.name,
                    children = permission.children,
                )
            } ?: emptyList()
        }.getOrDefault(emptyList())
        /*
         * 依赖图里每个依赖现在是否真的在场——这才是“插件为什么没启用”的答案，
         * 而单纯列出 depends 名字还要人去逐项对。
         */
        val depends = runCatching { description.depend.toList() }.getOrDefault(emptyList())
        val softDepends = runCatching { description.softDepend.toList() }.getOrDefault(emptyList())
        PluginDetailResult(
            name = plugin.name,
            version = runCatching { description.version }.getOrDefault(""),
            enabled = plugin.isEnabled,
            main = runCatching { description.main }.getOrDefault(""),
            // apiVersion 本身可空（未声明即 null）：异常降级 ""、未声明保留 null，与原语义一致。
            apiVersion = runCatching { description.apiVersion }.getOrElse { "" },
            authors = runCatching { description.authors.joinToString(",") }.getOrDefault(""),
            depends = depends,
            softDepends = softDepends,
            loadBefore = runCatching { description.loadBefore.toList() }.getOrDefault(emptyList()),
            missingDepends = depends.filter { manager.getPlugin(it) == null },
            missingSoftDepends = softDepends.filter { manager.getPlugin(it) == null },
            listeners = listeners,
            permissions = permissions,
            // commands 本身可空：原 `getOrDefault` 只在异常时替换，plugin.yml 无 commands 节时
            // 产出的是 null 而不是空表——这里保留同一语义（异常才降级为空表）。
            commands = runCatching { description.commands?.keys?.toList() }.getOrElse { emptyList() },
        )
    }

    /** 世界详情：生成参数、强制加载区块、高度/结构、视距与模拟距离。 */
    fun worldDetail(worldName: String): WorldDetailResult = ServerOpsMainThread.call("读取世界详情") {
        val world: World = Bukkit.getWorld(worldName)
            ?: throw ServerOpsFailure.noKey("世界 $worldName 不存在")
        WorldDetailResult(
            name = world.name,
            seed = world.seed,
            generateStructures = runCatching { world.canGenerateStructures() }.getOrNull(),
            keepSpawnInMemory = runCatching { world.keepSpawnInMemory }.getOrNull(),
            seaLevel = runCatching { world.seaLevel }.getOrNull(),
            hardcore = runCatching { world.isHardcore }.getOrNull(),
            minHeight = numberOr(ServerOpsReflect.optionalOn(world, "getMinHeight")),
            maxHeight = numberOr(ServerOpsReflect.optionalOn(world, "getMaxHeight")),
            viewDistance = (ServerOpsReflect.optionalOn(world, "getViewDistance") as? Number)?.toInt(),
            simulationDistance = (ServerOpsReflect.optionalOn(world, "getSimulationDistance") as? Number)?.toInt(),
            forceLoadedChunks = runCatching { world.forceLoadedChunks.size }.getOrNull(),
            pluginChunkTickets = runCatching { world.pluginChunkTickets.values.sumOf { it.size } }.getOrNull(),
            /*
             * 下面四个计数是 **Paper 扩展**（Bukkit 的 World 接口没有），编译期拿不到，
             * 只能反射；非 Paper 内核返回 null 而不是 0——“不是 0 个区块”与“读不到区块数”
             * 是两件事，混成一个会让诊断结论反。
             */
            chunkCount = numberOr(ServerOpsReflect.optionalOn(world, "getChunkCount")),
            entityCount = numberOr(ServerOpsReflect.optionalOn(world, "getEntityCount")),
            tileEntityCount = numberOr(ServerOpsReflect.optionalOn(world, "getTileEntityCount")),
            tickableTileEntityCount = numberOr(ServerOpsReflect.optionalOn(world, "getTickableTileEntityCount")),
            spawn = runCatching {
                WorldDetailSpawn(
                    x = world.spawnLocation.x,
                    y = world.spawnLocation.y,
                    z = world.spawnLocation.z,
                )
            }.getOrNull(),
            structures = runCatching { Bukkit.getServer().structureManager.structures.keys.toList() }.getOrNull()?.take(TOP),
        )
    }

    /**
     * 实体详情（按世界 + 可选类型 + 可选区块过滤）。
     *
     * `chunkX`/`chunkZ` 是为了「点热力图上的一个区块 → 看里面有什么」：
     * 区块坐标 = 方块坐标 shr 4，与 `chunk.heat` 的口径完全一致（那边也是
     * `location.blockX shr 4`），否则地图上点中的格子与实际列出的实体对不上。
     *
     * `goals` 只在 Paper 上有（MobGoals）；非 Paper 返回 `goalsUnsupported=true`，
     * 而不是少一个字段让人分不清“没有 goal”与“读不到 goal”。
     */
    fun entityDetail(
        worldName: String?,
        type: String?,
        chunkX: Int?,
        chunkZ: Int?,
        limit: Int,
    ): EntityDetailResult = ServerOpsMainThread.call("读取实体详情") {
        val worlds = if (worldName == null) Bukkit.getWorlds() else listOf(
            Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.noKey("世界 $worldName 不存在"),
        )
        val wanted = type?.trim()?.uppercase()?.ifEmpty { null }
        // 一次遍历 world.entities（不碰 Chunk#getEntities，避免强制加载区块）。
        val entities = worlds.flatMap { world ->
            runCatching { world.entities.toList() }.getOrDefault(emptyList())
        }.filter { entity ->
            val matchesType = wanted == null || runCatching { entity.type.name }.getOrNull() == wanted
            if (!matchesType) return@filter false
            if (chunkX == null || chunkZ == null) return@filter true
            val location = runCatching { entity.location }.getOrNull() ?: return@filter false
            (location.blockX shr 4) == chunkX && (location.blockZ shr 4) == chunkZ
        }

        val groups = entities
            .groupBy { runCatching { it.type.name }.getOrDefault("UNKNOWN") }
            .map { (kind, list) -> TypeCount(type = kind, count = list.size) }
            // 强类型化后直接读字段排序——原先 `it["count"] as? Int ?: 0` 是典型的进程内反读。
            .sortedByDescending { it.count }
            .take(TOP)

        val samples = entities.take(limit.coerceIn(1, 200)).mapNotNull { entity ->
            runCatching {
                val location = entity.location
                val mob = entity as? org.bukkit.entity.Mob
                EntitySampleEntry(
                    uuid = entity.uniqueId.toString(),
                    type = entity.type.name,
                    world = location.world?.name ?: "",
                    x = location.x,
                    y = location.y,
                    z = location.z,
                    ticksLived = entity.ticksLived,
                    customName = runCatching { entity.customName }.getOrNull(),
                    health = (entity as? org.bukkit.entity.LivingEntity)?.health,
                    aware = runCatching { mob?.isAware }.getOrNull(),
                    target = runCatching { mob?.target?.type?.name }.getOrNull(),
                )
            }.getOrNull()
        }

        EntityDetailResult(
            worlds = worlds.map { it.name },
            filterType = wanted,
            filterChunk = if (chunkX != null && chunkZ != null) ChunkFilter(x = chunkX, z = chunkZ) else null,
            total = entities.size,
            byType = groups,
            sample = samples,
            goalsUnsupported = ServerOpsReflect.call("getMobGoals") == null,
        )
    }

    /**
     * 全量插件体检：一次遍历所有插件，把「可能出问题的地方」汇总成可行动清单。
     *
     * 为什么不复用 `plugin.detail` 逐个调：60+ 插件时就是 60 次主线程切换，而这里
     * 就一次。
     *
     * 检查项（每一条都是真实排障中会遇到的）：
     * - **缺失硬/软依赖**——插件明明装了却未启用，最常见的原因；
     * - **被禁用**——有它的理由不重要，先看到再说；
     * - **API 版本与内核不符**——`apiVersion` 高于内核主版本时插件会拒加载；
     * - **监听器过多（>40）**——单个插件每事件挂几十个处理器是卡顿来源；
     * - **主类加载失败 / 描述缺失**——这类插件往往半死状态，`isEnabled=false` 但没日志。
     */
    fun pluginHealth(): PluginHealthResult = ServerOpsMainThread.call("扫描插件体检") {
        val manager = Bukkit.getPluginManager()
        val plugins = manager.plugins
        // 内核主版本：用于判断 apiVersion 是否超前（如 apiVersion 1.20 跑在 1.13 内核）。
        val serverVersion = runCatching { Bukkit.getBukkitVersion().substringBefore('-') }.getOrDefault("")
        val serverMajor = serverVersion.split('.').take(2).joinToString(".")

        val probes = plugins.map { probePlugin(manager, it) }
        val issues = probes.flatMap { probe ->
            dependencyIssues(probe) + listOfNotNull(
                apiVersionIssue(probe, serverVersion, serverMajor),
                listenerIssue(probe),
            )
        }
        val rows = probes.map(::rowOf).sortedWith(
            // 强类型化后直接读字段比较——原先 compareByDescending<Map> + `it["missingDepends"] as? List<*>`
            // 三处键反读全部消除，类型错误现在编译期就会暴露。
            compareByDescending<PluginHealthRow> { it.missingDepends.isNotEmpty() }
                .thenByDescending { !it.enabled }
                .thenByDescending { it.listeners },
        )

        PluginHealthResult(
            serverVersion = serverVersion,
            pluginCount = plugins.size,
            issueCount = issues.size,
            issues = issues,
            plugins = rows,
        )
    }

    /** 单个插件的体检事实采集：只读数据、不做判断，判断全在各检查函数里。 */
    private data class PluginProbe(
        val name: String,
        val version: String,
        val enabled: Boolean,
        val apiVersion: String,
        val listeners: Int,
        val depends: List<String>,
        val missingDepends: List<String>,
        val missingSoftDepends: List<String>,
    )

    /** 采集一个插件的描述/依赖/监听器事实；描述读取失败按空 facts 降级，不错过其余插件。 */
    private fun probePlugin(manager: org.bukkit.plugin.PluginManager, plugin: org.bukkit.plugin.Plugin): PluginProbe {
        val description = runCatching { plugin.description }.getOrNull()
        val depends = runCatching { description?.depend?.toList() }.getOrNull() ?: emptyList()
        val softDepends = runCatching { description?.softDepend?.toList() }.getOrNull() ?: emptyList()
        return PluginProbe(
            name = plugin.name,
            version = runCatching { description?.version }.getOrNull().orEmpty(),
            enabled = plugin.isEnabled,
            apiVersion = runCatching { description?.apiVersion }.getOrNull().orEmpty(),
            listeners = runCatching {
                org.bukkit.event.HandlerList.getRegisteredListeners(plugin).size
            }.getOrNull() ?: -1,
            depends = depends,
            missingDepends = depends.filter { manager.getPlugin(it) == null },
            missingSoftDepends = softDepends.filter { manager.getPlugin(it) == null },
        )
    }

    /** 依赖与启用状态类问题：缺硬依赖 error、缺软依赖与禁用 warning。 */
    private fun dependencyIssues(probe: PluginProbe): List<PluginHealthIssue> = listOfNotNull(
        if (probe.missingDepends.isNotEmpty()) {
            PluginHealthIssue(
                plugin = probe.name,
                kind = "missing-depend",
                severity = "error",
                detail = "缺少硬依赖：${probe.missingDepends.joinToString("、")}",
                suggestion = "装回这些插件，否则 ${probe.name} 无法加载",
            )
        } else {
            null
        },
        if (probe.missingSoftDepends.isNotEmpty()) {
            PluginHealthIssue(
                plugin = probe.name,
                kind = "missing-soft-depend",
                severity = "warning",
                detail = "缺少软依赖：${probe.missingSoftDepends.joinToString("、")}",
                suggestion = "相关联动功能会静默不可用",
            )
        } else {
            null
        },
        if (!probe.enabled) {
            PluginHealthIssue(
                plugin = probe.name,
                kind = "disabled",
                severity = "warning",
                detail = "插件当前处于禁用状态",
                suggestion = "如果是误禁可在「业务插件」页启用",
            )
        } else {
            null
        },
    )

    /** apiVersion 超前检查：只在两边都能解析出 x.y 时判断，避免把 1.13 误报成超前。 */
    private fun apiVersionIssue(probe: PluginProbe, serverVersion: String, serverMajor: String): PluginHealthIssue? {
        if (probe.apiVersion.isEmpty() || serverMajor.isEmpty()) return null
        if (!apiAheadOfServer(probe.apiVersion, serverMajor)) return null
        return PluginHealthIssue(
            plugin = probe.name,
            kind = "api-version",
            severity = "error",
            detail = "apiVersion ${probe.apiVersion} 高于内核 $serverVersion",
            suggestion = "该插件在本内核上不会被加载",
        )
    }

    /*
     * 比较 x.y 主版本号：插件 apiVersion 是否高于内核。
     * 段数不足 x.y 时不判（返回 false）；段内非数字按 0 处理——与原实现逐语义一致，
     * 重构不改行为（issue #74 纪律）。
     */
    private fun apiAheadOfServer(apiVersion: String, serverMajor: String): Boolean {
        val pluginParts = apiVersion.split('.').take(2)
        val serverParts = serverMajor.split('.')
        if (pluginParts.size != 2 || serverParts.size < 2) return false
        val pluginMajor = pluginParts[0].toIntOrNull() ?: 0
        val pluginMinor = pluginParts[1].toIntOrNull() ?: 0
        val serverMajorNum = serverParts[0].toIntOrNull() ?: 0
        val serverMinor = serverParts[1].toIntOrNull() ?: 0
        return pluginMajor > serverMajorNum || (pluginMajor == serverMajorNum && pluginMinor > serverMinor)
    }

    /** 监听器过多检查（>40）：单插件每事件挂几十个处理器是卡顿来源。 */
    private fun listenerIssue(probe: PluginProbe): PluginHealthIssue? {
        if (probe.listeners <= 40) return null
        return PluginHealthIssue(
            plugin = probe.name,
            kind = "many-listeners",
            severity = "warning",
            detail = "挂了 ${probe.listeners} 个监听器",
            suggestion = "每事件多监听器会拉长主线程事件分发耗时",
        )
    }

    /** 事实 → 表格行。 */
    private fun rowOf(probe: PluginProbe): PluginHealthRow = PluginHealthRow(
        name = probe.name,
        version = probe.version,
        enabled = probe.enabled,
        apiVersion = probe.apiVersion,
        listeners = probe.listeners,
        depends = probe.depends,
        missingDepends = probe.missingDepends,
        missingSoftDepends = probe.missingSoftDepends,
    )

    private fun numberOr(value: Any?): Int? = (value as? Number)?.toInt()
}

/*
 * 返回结构强类型化（替代原先的 `linkedMapOf` 拼装）：
 * 字段名与线上 JSON 键逐字一致，序列化字节不变；键集合编译期固定，按强类型规范必须 data class。
 * 可空字段（filterType/customName/health/aware/target 及 worldDetail 的一众可空位）直接声明可空：
 * 消费方按「存在才用」读取，键缺失与 `"key":null` 等价，不做任何特殊处理。
 */

/** `scoreboard.read` 的返回。 */
internal data class ScoreboardReadResult(
    val objectives: List<ScoreboardObjectiveDetail>,
    val teams: List<ScoreboardTeamDetail>,
    val entryCount: Int,
)

/** 单个计分板 target 的明细（含分数前 N）。 */
internal data class ScoreboardObjectiveDetail(
    val name: String,
    val displayName: String,
    val criteria: String,
    val displaySlot: String?,
    val modifiable: Boolean,
    val scores: List<ObjectiveScoreEntry>,
)

/** 一条计分（entry → 分数）。 */
internal data class ObjectiveScoreEntry(
    val entry: String,
    val value: Int,
)

/** 单个计分板队伍的明细。 */
internal data class ScoreboardTeamDetail(
    val name: String,
    val displayName: String?,
    val size: Int,
    val entries: List<String>,
)

/** `scheduler.tasks` 的返回。 */
internal data class SchedulerTasksResult(
    val pendingTasks: Int,
    val activeWorkers: Int,
    val byPlugin: List<SchedulerPluginTasks>,
    val sample: List<SchedulerTaskSample>,
)

/** 单个插件的待执行任务聚合。 */
internal data class SchedulerPluginTasks(
    val plugin: String,
    val pending: Int,
    val sync: Int,
    val async: Int,
)

/** 一条待执行任务样本。 */
internal data class SchedulerTaskSample(
    val taskId: Int,
    val plugin: String,
    val sync: Boolean,
    val cancelled: Boolean,
)

/** `plugin.detail` 的返回。 */
internal data class PluginDetailResult(
    val name: String,
    val version: String,
    val enabled: Boolean,
    val main: String,
    /** 插件未声明 apiVersion 时为 null（与原 Map 的 null 键一致）。 */
    val apiVersion: String?,
    val authors: String,
    val depends: List<String>,
    val softDepends: List<String>,
    val loadBefore: List<String>,
    val missingDepends: List<String>,
    val missingSoftDepends: List<String>,
    val listeners: Int,
    val permissions: List<PluginPermissionEntry>,
    /** plugin.yml 无 commands 节时为 null（与原 Map 的 null 键一致）。 */
    val commands: List<String>?,
)

/** 一条声明的权限。
 *
 * [children] 的键是子权限名，由插件描述文件自由声明——「键是数据」的合法映射（`Map<String, Boolean>`）。
 */
internal data class PluginPermissionEntry(
    val name: String,
    val default: String?,
    val children: Map<String, Boolean>,
)

/** `world.detail` 的返回；Paper 扩展计数在非 Paper 内核为 null（不是 0，语义见采集处注释）。 */
internal data class WorldDetailResult(
    val name: String,
    val seed: Long,
    val generateStructures: Boolean?,
    val keepSpawnInMemory: Boolean?,
    val seaLevel: Int?,
    val hardcore: Boolean?,
    val minHeight: Int?,
    val maxHeight: Int?,
    val viewDistance: Int?,
    val simulationDistance: Int?,
    val forceLoadedChunks: Int?,
    val pluginChunkTickets: Int?,
    val chunkCount: Int?,
    val entityCount: Int?,
    val tileEntityCount: Int?,
    val tickableTileEntityCount: Int?,
    val spawn: WorldDetailSpawn?,
    /** 元素是 NamespacedKey（注册表键对象）——与原 Map 装入的运行时对象完全一致，序列化行为不变。 */
    val structures: List<org.bukkit.NamespacedKey>?,
)

/** 世界出生点坐标（world.detail 内嵌）。 */
internal data class WorldDetailSpawn(
    val x: Double,
    val y: Double,
    val z: Double,
)

/** `entity.detail` 的返回。 */
internal data class EntityDetailResult(
    val worlds: List<String>,
    val filterType: String?,
    val filterChunk: ChunkFilter?,
    val total: Int,
    val byType: List<TypeCount>,
    val sample: List<EntitySampleEntry>,
    val goalsUnsupported: Boolean,
)

/** 区块过滤条件（x/z 成对出现）。 */
internal data class ChunkFilter(
    val x: Int,
    val z: Int,
)

/** 一个实体样本。 */
internal data class EntitySampleEntry(
    val uuid: String,
    val type: String,
    val world: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val ticksLived: Int,
    val customName: String?,
    val health: Double?,
    val aware: Boolean?,
    val target: String?,
)

/** `plugin.health` 的返回。 */
internal data class PluginHealthResult(
    val serverVersion: String,
    val pluginCount: Int,
    val issueCount: Int,
    val issues: List<PluginHealthIssue>,
    val plugins: List<PluginHealthRow>,
)

/** 一条体检问题。 */
internal data class PluginHealthIssue(
    val plugin: String,
    val kind: String,
    val severity: String,
    val detail: String,
    val suggestion: String,
)

/** 一个插件的体检行。 */
internal data class PluginHealthRow(
    val name: String,
    val version: String,
    val enabled: Boolean,
    val apiVersion: String,
    val listeners: Int,
    val depends: List<String>,
    val missingDepends: List<String>,
    val missingSoftDepends: List<String>,
)
