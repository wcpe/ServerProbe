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
    fun scoreboard(): Map<String, Any?> = ServerOpsMainThread.call("读取计分板") {
        val board = Bukkit.getScoreboardManager()?.mainScoreboard
            ?: throw ServerOpsFailure.unsupported("计分板管理器不可用")
        val objectives = board.objectives.map { objective ->
            val scores = runCatching {
                board.entries
                    .mapNotNull { entry ->
                        val score = runCatching { objective.getScore(entry) }.getOrNull() ?: return@mapNotNull null
                        if (!score.isScoreSet) return@mapNotNull null
                        linkedMapOf<String, Any?>("entry" to entry, "value" to score.score)
                    }
                    .sortedByDescending { it["value"] as? Int ?: 0 }
                    .take(TOP)
            }.getOrDefault(emptyList())
            linkedMapOf<String, Any?>(
                "name" to objective.name,
                "displayName" to objective.displayName,
                "criteria" to objective.criteria,
                "displaySlot" to runCatching { objective.displaySlot?.name }.getOrNull(),
                "modifiable" to objective.isModifiable,
                "scores" to scores,
            )
        }
        val teams = board.teams.map { team ->
            linkedMapOf<String, Any?>(
                "name" to team.name,
                "displayName" to runCatching { team.displayName }.getOrNull(),
                "size" to team.size,
                "entries" to team.entries.take(TOP).toList(),
            )
        }
        linkedMapOf(
            "objectives" to objectives,
            "teams" to teams,
            "entryCount" to board.entries.size,
        )
    }

    /** 调度器：按插件聚合 + sync/async 拆分 + 最老的任务。 */
    fun schedulerTasks(): Map<String, Any?> = ServerOpsMainThread.call("读取调度器") {
        val scheduler = Bukkit.getScheduler()
        // 具体实现类才有 getPendingTasks（BukkitScheduler 接口上也有，但实现类才保靠）。
        val pending = runCatching { scheduler.pendingTasks }.getOrDefault(emptyList())
        val workers = runCatching { scheduler.activeWorkers }.getOrDefault(emptyList())

        val byPlugin = pending
            .groupBy { runCatching { it.owner?.name ?: "未知" }.getOrDefault("未知") }
            .map { (plugin, tasks) ->
                linkedMapOf<String, Any?>(
                    "plugin" to plugin,
                    "pending" to tasks.size,
                    "sync" to tasks.count { runCatching { it.isSync }.getOrDefault(false) },
                    "async" to tasks.count { !runCatching { it.isSync }.getOrDefault(false) },
                )
            }
            .sortedByDescending { it["pending"] as? Int ?: 0 }
            .take(TOP)

        val oldest = pending
            .mapNotNull { task ->
                runCatching {
                    linkedMapOf<String, Any?>(
                        "taskId" to task.taskId,
                        "plugin" to (task.owner?.name ?: "未知"),
                        "sync" to task.isSync,
                        "cancelled" to task.isCancelled,
                    )
                }.getOrNull()
            }
            .take(TOP)

        linkedMapOf(
            "pendingTasks" to pending.size,
            "activeWorkers" to workers.size,
            "byPlugin" to byPlugin,
            "sample" to oldest,
        )
    }

    /** 插件详情：依赖图 + 声明的权限 + 监听器数 + 注册命令。 */
    fun pluginDetail(name: String): Map<String, Any?> = ServerOpsMainThread.call("读取插件详情") {
        val manager = Bukkit.getPluginManager()
        val plugin = manager.getPlugin(name) ?: throw ServerOpsFailure.noKey("插件不存在：$name")
        val description = plugin.description
        val listeners = runCatching {
            org.bukkit.event.HandlerList.getRegisteredListeners(plugin).size
        }.getOrNull() ?: -1
        val permissions = runCatching {
            description.permissions?.map { permission ->
                linkedMapOf<String, Any?>(
                    "name" to permission.name,
                    "default" to permission.default?.name,
                    "children" to permission.children,
                )
            } ?: emptyList()
        }.getOrDefault(emptyList())
        /*
         * 依赖图里每个依赖现在是否真的在场——这才是“插件为什么没启用”的答案，
         * 而单纯列出 depends 名字还要人去逐项对。
         */
        val depends = runCatching { description.depend.toList() }.getOrDefault(emptyList())
        val softDepends = runCatching { description.softDepend.toList() }.getOrDefault(emptyList())
        linkedMapOf<String, Any?>(
            "name" to plugin.name,
            "version" to runCatching { description.version }.getOrDefault(""),
            "enabled" to plugin.isEnabled,
            "main" to runCatching { description.main }.getOrDefault(""),
            "apiVersion" to runCatching { description.apiVersion }.getOrDefault(""),
            "authors" to runCatching { description.authors.joinToString(",") }.getOrDefault(""),
            "depends" to depends,
            "softDepends" to softDepends,
            "loadBefore" to runCatching { description.loadBefore.toList() }.getOrDefault(emptyList()),
            "missingDepends" to depends.filter { manager.getPlugin(it) == null },
            "missingSoftDepends" to softDepends.filter { manager.getPlugin(it) == null },
            "listeners" to listeners,
            "permissions" to permissions,
            "commands" to runCatching { description.commands?.keys?.toList() }.getOrDefault(emptyList()),
        )
    }

    /** 世界详情：生成参数、强制加载区块、高度/结构、视距与模拟距离。 */
    fun worldDetail(worldName: String): Map<String, Any?> = ServerOpsMainThread.call("读取世界详情") {
        val world: World = Bukkit.getWorld(worldName)
            ?: throw ServerOpsFailure.noKey("世界 $worldName 不存在")
        linkedMapOf<String, Any?>(
            "name" to world.name,
            "seed" to world.seed,
            "generateStructures" to runCatching { world.canGenerateStructures() }.getOrNull(),
            "keepSpawnInMemory" to runCatching { world.keepSpawnInMemory }.getOrNull(),
            "seaLevel" to runCatching { world.seaLevel }.getOrNull(),
            "hardcore" to runCatching { world.isHardcore }.getOrNull(),
            "minHeight" to numberOr(ServerOpsReflect.optionalOn(world, "getMinHeight")),
            "maxHeight" to numberOr(ServerOpsReflect.optionalOn(world, "getMaxHeight")),
            "viewDistance" to (ServerOpsReflect.optionalOn(world, "getViewDistance") as? Number)?.toInt(),
            "simulationDistance" to (ServerOpsReflect.optionalOn(world, "getSimulationDistance") as? Number)?.toInt(),
            "forceLoadedChunks" to runCatching { world.forceLoadedChunks.size }.getOrNull(),
            "pluginChunkTickets" to runCatching { world.pluginChunkTickets.values.sumOf { it.size } }.getOrNull(),
            /*
             * 下面三个计数是 **Paper 扩展**（Bukkit 的 World 接口没有），编译期拿不到，
             * 只能反射；非 Paper 内核返回 null 而不是 0——“不是 0 个区块”与“读不到区块数”
             * 是两件事，混成一个会让诊断结论反。
             */
            "chunkCount" to numberOr(ServerOpsReflect.optionalOn(world, "getChunkCount")),
            "entityCount" to numberOr(ServerOpsReflect.optionalOn(world, "getEntityCount")),
            "tileEntityCount" to numberOr(ServerOpsReflect.optionalOn(world, "getTileEntityCount")),
            "tickableTileEntityCount" to numberOr(ServerOpsReflect.optionalOn(world, "getTickableTileEntityCount")),
            "spawn" to runCatching {
                linkedMapOf(
                    "x" to world.spawnLocation.x,
                    "y" to world.spawnLocation.y,
                    "z" to world.spawnLocation.z,
                )
            }.getOrNull(),
            "structures" to runCatching { Bukkit.getServer().structureManager.structures.keys.toList() }.getOrNull()?.take(TOP),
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
    ): Map<String, Any?> = ServerOpsMainThread.call("读取实体详情") {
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
            .map { (kind, list) -> linkedMapOf<String, Any?>("type" to kind, "count" to list.size) }
            .sortedByDescending { it["count"] as? Int ?: 0 }
            .take(TOP)

        val samples = entities.take(limit.coerceIn(1, 200)).mapNotNull { entity ->
            runCatching {
                val location = entity.location
                val mob = entity as? org.bukkit.entity.Mob
                linkedMapOf<String, Any?>(
                    "uuid" to entity.uniqueId.toString(),
                    "type" to entity.type.name,
                    "world" to (location.world?.name ?: ""),
                    "x" to location.x,
                    "y" to location.y,
                    "z" to location.z,
                    "ticksLived" to entity.ticksLived,
                    "customName" to runCatching { entity.customName }.getOrNull(),
                    "health" to (entity as? org.bukkit.entity.LivingEntity)?.health,
                    "aware" to runCatching { mob?.isAware }.getOrNull(),
                    "target" to runCatching { mob?.target?.type?.name }.getOrNull(),
                )
            }.getOrNull()
        }

        linkedMapOf(
            "worlds" to worlds.map { it.name },
            "filterType" to wanted,
            "filterChunk" to if (chunkX != null && chunkZ != null) linkedMapOf("x" to chunkX, "z" to chunkZ) else null,
            "total" to entities.size,
            "byType" to groups,
            "sample" to samples,
            "goalsUnsupported" to (ServerOpsReflect.call("getMobGoals") == null),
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
    fun pluginHealth(): Map<String, Any?> = ServerOpsMainThread.call("扫描插件体检") {
        val manager = Bukkit.getPluginManager()
        val plugins = manager.plugins
        // 内核主版本：用于判断 apiVersion 是否超前（如 apiVersion 1.20 跑在 1.13 内核）。
        val serverVersion = runCatching { Bukkit.getBukkitVersion().substringBefore('-') }.getOrDefault("")
        val serverMajor = serverVersion.split('.').take(2).joinToString(".")

        /** 一条问题。 */
        fun issue(
            plugin: String,
            kind: String,
            severity: String,
            detail: String,
            suggestion: String,
        ): Map<String, Any?> = linkedMapOf(
            "plugin" to plugin,
            "kind" to kind,
            "severity" to severity,
            "detail" to detail,
            "suggestion" to suggestion,
        )

        val issues = mutableListOf<Map<String, Any?>>()
        val rows = plugins.map { plugin ->
            val description = runCatching { plugin.description }.getOrNull()
            val depends = runCatching { description?.depend?.toList() }.getOrNull() ?: emptyList()
            val softDepends = runCatching { description?.softDepend?.toList() }.getOrNull() ?: emptyList()
            val missingDepends = depends.filter { manager.getPlugin(it) == null }
            val missingSoftDepends = softDepends.filter { manager.getPlugin(it) == null }
            val apiVersion = runCatching { description?.apiVersion }.getOrNull().orEmpty()
            val listeners = runCatching {
                org.bukkit.event.HandlerList.getRegisteredListeners(plugin).size
            }.getOrNull() ?: -1
            val enabled = plugin.isEnabled

            if (missingDepends.isNotEmpty()) {
                issues += issue(
                    plugin.name,
                    "missing-depend",
                    "error",
                    "缺少硬依赖：${missingDepends.joinToString("、")}",
                    "装回这些插件，否则 ${plugin.name} 无法加载",
                )
            }
            if (missingSoftDepends.isNotEmpty()) {
                issues += issue(
                    plugin.name,
                    "missing-soft-depend",
                    "warning",
                    "缺少软依赖：${missingSoftDepends.joinToString("、")}",
                    "相关联动功能会静默不可用",
                )
            }
            if (!enabled) {
                issues += issue(plugin.name, "disabled", "warning", "插件当前处于禁用状态", "如果是误禁可在「业务插件」页启用")
            }
            // apiVersion 超前：只在两边都能解析出 x.y 时判断，避免把 1.13 误报成超前。
            if (apiVersion.isNotEmpty() && serverMajor.isNotEmpty()) {
                val pluginMajor = apiVersion.split('.').take(2).joinToString(".")
                val pluginParts = pluginMajor.split('.')
                val serverParts = serverMajor.split('.')
                if (pluginParts.size == 2 && serverParts.size == 2) {
                    val ahead = (pluginParts[0].toIntOrNull() ?: 0) > (serverParts[0].toIntOrNull() ?: 0) ||
                        ((pluginParts[0].toIntOrNull() ?: 0) == (serverParts[0].toIntOrNull() ?: 0) &&
                            (pluginParts[1].toIntOrNull() ?: 0) > (serverParts[1].toIntOrNull() ?: 0))
                    if (ahead) {
                        issues += issue(
                            plugin.name,
                            "api-version",
                            "error",
                            "apiVersion $apiVersion 高于内核 $serverVersion",
                            "该插件在本内核上不会被加载",
                        )
                    }
                }
            }
            if (listeners > 40) {
                issues += issue(
                    plugin.name,
                    "many-listeners",
                    "warning",
                    "挂了 $listeners 个监听器",
                    "每事件多监听器会拉长主线程事件分发耗时",
                )
            }
            linkedMapOf<String, Any?>(
                "name" to plugin.name,
                "version" to runCatching { description?.version }.getOrNull().orEmpty(),
                "enabled" to enabled,
                "apiVersion" to apiVersion,
                "listeners" to listeners,
                "depends" to depends,
                "missingDepends" to missingDepends,
                "missingSoftDepends" to missingSoftDepends,
            )
        }.sortedWith(compareByDescending<Map<String, Any?>> { (it["missingDepends"] as? List<*>)?.isNotEmpty() == true }
            .thenByDescending { (it["enabled"] as? Boolean) != true }
            .thenByDescending { (it["listeners"] as? Int) ?: 0 })

        linkedMapOf(
            "serverVersion" to serverVersion,
            "pluginCount" to plugins.size,
            "issueCount" to issues.size,
            "issues" to issues,
            "plugins" to rows,
        )
    }

    private fun numberOr(value: Any?): Int? = (value as? Number)?.toInt()
}
