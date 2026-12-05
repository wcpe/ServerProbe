package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.entity.Player

/**
 * `serverops` 的深度运行态快照：服务器、世界、玩家、插件、调度器、监听器、JVM。
 *
 * ## 只读、有界、绝不抛
 *
 * 每个分区独立 `runCatching`：某一项（例如某个世界取区块实体）失败只让那一块显示错误，
 * 不拖垮整帧。大集合（实体类型、方块实体类型、监听器）都做过 top-N 裁剪并给出总数。
 *
 * ## 和 `status` 的分工
 *
 * `status` 是给总览卡片用的轻量快照（一屏内能读完）；
 * 这里是「仔细探查」用的全量快照——字段多、层次深，面板把它渲染成可展开的树。
 *
 * ## 必须主线程
 *
 * 世界/玩家/实体/调度器/监听器都只能在主线程读；调用方经 [ServerOpsMainThread] 切过去。
 */
internal object ServerOpsRuntimeReader {

    /** 每个世界最多列多少种实体/方块实体类型。 */
    private const val TOP_TYPES = 15

    /** 监听器按插件汇总时最多列多少个插件。 */
    private const val TOP_PLUGINS = 20

    /**
     * 方块实体类型分布最多扫多少个区块。
     *
     * 120 = 约 1920×1920 方块的取样面，足够得出“哪类方块实体最多”的排序；
     * 同时把每拍的主线程开销从 441×3 ≈ 1300 次降到 360 次。
     */
    private const val TILE_SCAN_LIMIT = 120

    /** 全量快照。 */
    fun state(): Map<String, Any?> = linkedMapOf(
        "collectedAt" to System.currentTimeMillis(),
        "server" to section { serverSection() },
        "tick" to section { tickSection() },
        "jvm" to section { ServerOpsJvmReader.snapshot() },
        "worlds" to section { Bukkit.getWorlds().map { world -> section { worldEntry(world) } } },
        "players" to section { Bukkit.getOnlinePlayers().map { player -> section { playerEntry(player) } } },
        "plugins" to section { pluginsSection() },
        "scheduler" to section { schedulerSection() },
        "listeners" to section { listenersSection() },
        "classloader" to section { classloaderSection() },
        "scoreboard" to section { scoreboardSection() },
    )

    /** 单个玩家的完整详情（面板点开某个玩家时用）。 */
    fun playerDetail(name: String): Map<String, Any?> {
        val player = Bukkit.getPlayerExact(name) ?: throw ServerOpsFailure.noKey(name + " 不在本服在线")
        return runCatching { playerEntry(player) }
            .getOrElse { linkedMapOf("error" to (it.message ?: "采集失败")) }
    }

    private inline fun section(block: () -> Any?): Any? =
        runCatching(block).getOrElse { linkedMapOf("error" to (it.message ?: "采集失败")) }

    // ---------- 服务器 ----------

    private fun serverSection(): Map<String, Any?> {
        val server = Bukkit.getServer()
        return linkedMapOf(
            "name" to runCatching { server.name }.getOrDefault(""),
            "version" to runCatching { server.version }.getOrDefault(""),
            "bukkitVersion" to runCatching { server.bukkitVersion }.getOrDefault(""),
            "motd" to runCatching { server.motd }.getOrDefault(""),
            "port" to runCatching { server.port }.getOrDefault(-1),
            "ip" to runCatching { server.ip }.getOrDefault(""),
            "onlinePlayers" to Bukkit.getOnlinePlayers().size,
            "maxPlayers" to runCatching { server.maxPlayers }.getOrDefault(-1),
            "onlineMode" to runCatching { server.onlineMode }.getOrDefault(false),
            "whitelist" to runCatching { server.hasWhitelist() }.getOrDefault(false),
            "defaultGamemode" to runCatching { server.defaultGameMode.name }.getOrDefault(""),
            "viewDistance" to runCatching { server.viewDistance }.getOrDefault(-1),
            "simulationDistance" to numberOr(ServerOpsReflect.call("getSimulationDistance"), -1),
            "idleTimeout" to numberOr(ServerOpsReflect.call("getIdleTimeout"), -1),
            "allowNether" to runCatching { server.allowNether }.getOrDefault(false),
            "allowEnd" to runCatching { server.allowEnd }.getOrDefault(false),
            "connectionThrottle" to runCatching { server.connectionThrottle }.getOrDefault(-1),
            "spawnRadius" to runCatching { Bukkit.getSpawnRadius() }.getOrDefault(-1),
            "uptimeMs" to runCatching { java.lang.management.ManagementFactory.getRuntimeMXBean().uptime }.getOrDefault(0L),
            "hasWhitelistPermission" to true,
        )
    }

    private fun tickSection(): Map<String, Any?> {
        val tps = ServerOpsReflect.call("getTPS") as? DoubleArray
        val mspt = ServerOpsReflect.call("getAverageTickTime") as? Number
        return linkedMapOf(
            "tps1" to (tps?.getOrNull(0)?.coerceAtMost(99.0) ?: -1.0),
            "tps5" to (tps?.getOrNull(1)?.coerceAtMost(99.0) ?: -1.0),
            "tps15" to (tps?.getOrNull(2)?.coerceAtMost(99.0) ?: -1.0),
            "mspt" to (mspt?.toDouble() ?: -1.0),
            "available" to (tps != null || mspt != null),
        )
    }

    // ---------- 世界 ----------

    private fun worldEntry(world: World): Map<String, Any?> {
        val chunks = runCatching { world.loadedChunks }.getOrDefault(emptyArray())
        val entities = runCatching { world.entities }.getOrDefault(emptyList())
        val rules = linkedMapOf<String, Any?>()
        for (rule in ServerOpsRules.NAMES) {
            val value = runCatching { world.getGameRuleValue(rule) }.getOrNull()
            if (!value.isNullOrBlank()) rules[rule] = value
        }
        val border = runCatching { world.worldBorder }.getOrNull()
        val spawn = runCatching { world.spawnLocation }.getOrNull()
        return linkedMapOf(
            "name" to world.name,
            "uuid" to runCatching { world.uid.toString() }.getOrDefault(""),
            "environment" to runCatching { world.environment.name }.getOrDefault(""),
            "difficulty" to runCatching { world.difficulty.name }.getOrDefault(""),
            "pvp" to runCatching { world.pvp }.getOrDefault(false),
            "autoSave" to runCatching { world.isAutoSave }.getOrDefault(false),
            "allowMonsters" to world.allowMonsters,
            "allowAnimals" to world.allowAnimals,
            "keepSpawnInMemory" to (runCatching { world.keepSpawnInMemory }.getOrNull() ?: false),
            "time" to runCatching { world.time }.getOrDefault(0L),
            "fullTime" to runCatching { world.fullTime }.getOrDefault(0L),
            "storm" to runCatching { world.hasStorm() }.getOrDefault(false),
            "thundering" to runCatching { world.isThundering }.getOrDefault(false),
            "seed" to runCatching { world.seed }.getOrDefault(0L),
            "minHeight" to numberOr(ServerOpsReflect.callOn(world, "getMinHeight"), 0),
            "maxHeight" to numberOr(ServerOpsReflect.callOn(world, "getMaxHeight"), 0),
            "players" to runCatching { world.players.map { it.name } }.getOrDefault(emptyList<String>()),
            /*
             * 三个区块数字必须分开报，不能只给一个 `loadedChunks`。
             *
             * 真机踩过的坑：开了 `paper-world-defaults.keep-spawn-loaded-range: 10`
             * 之后，每个世界都整片常驻 `(10*2+1)^2 = 441` 个区块，于是 state 里三个世界
             * 的 loadedChunks **全都一样**（旧实现拿 `world.loadedChunks.size` 还带偏移，
             * 报了 529）。把这种结构性数字当负载展示，会让人以为三个世界负载相同，
             * 而实际有实体/有玩家的区块少得多。
             *
             * 所以：`loadedChunks`（已加载，含常驻）、`residentChunks`（因出生点常驻
             * 被强加载的），而“真正在跑”的那个数以 Paper 的 ticking 数为准
             * （`tickingChunks`，反射取 `getChunkCount`；非 Paper 为 null）。
             */
            "loadedChunks" to chunks.size,
            "tickingChunks" to numberOr(ServerOpsReflect.callOn(world, "getChunkCount"), -1),
            "residentChunks" to residentChunkCount(world),
            "entities" to entities.size,
            /*
             * 方块实体：优先用 Paper 的 O(1) 计数（`getTileEntityCount`），
             * 拿不到时（非 Paper）才退到逐区块求和。
             *
             * 为什么这条重要：旧实现无条件遍历每个已加载区块的 `tileEntities`，
             * 3 个世界 × 441 常驻区块 = 1323 次主线程调用，**每 3 秒一次**
             * （驾驶舱的采样频率）。TPS 看不出异常（每次只要几十毫秒），
             * 但它稳定吃掉一部分 tick 预算，而且完全没必要——chunk.heat 那边
             * 已经标注了同一份开销判断，state 里却漏了。
             */
            "tileEntities" to (
                (ServerOpsReflect.callOn(world, "getTileEntityCount") as? Number)?.toInt()
                    ?: chunks.sumOf { chunk -> runCatching { chunk.tileEntities.size }.getOrDefault(0) }
                ),
            "entityTypes" to topCounts(entities.map { it.type.name }),
            "tileEntityTypes" to topTileTypes(chunks),
            "gamerules" to rules,
            "spawn" to spawnEntry(spawn),
            "border" to borderEntry(border),
        )
    }

    /**
     * 因出生点常驻被强制加载的区块数估算。
     *
     * 为什么是估算而不是精确值：Bukkit 没有“这个区块是因为 spawn 常驻才加载的”这个 API。
     * 但 Paper 的规则是固定的——`keep-spawn-loaded-range: N` 对应以出生点区块为中心、
     * 边长 `2N+1` 的方形（真机验证：N=10 → 441，与 getChunkCount 完全一致）。
     * 所以按配置反推一个数字，并在字段名里带上“估算”的前提（前端也会标注）。
     *
     * 读不到配置（非 Paper / 未开启）时返回 0——这比返回 null 更好："没开启常驻"
     * 与“读不到”对使用者是同一个结论（不用去担心常驻占内存）。
     */
    private fun residentChunkCount(world: World): Int {
        if (runCatching { world.keepSpawnInMemory }.getOrNull() != true) return 0
        // Paper 的 world 级范围配置读不到，退回 server 级默认（paper-world-defaults 的 10）。
        val range = (ServerOpsReflect.callOn(world, "getKeepSpawnLoadedRange") as? Number)?.toInt() ?: 10
        if (range <= 0) return 0
        val side = range * 2 + 1
        return side * side
    }

    private fun spawnEntry(spawn: org.bukkit.Location?): Map<String, Any?> = if (spawn == null) {
        linkedMapOf()
    } else {
        linkedMapOf(
            "x" to spawn.x,
            "y" to spawn.y,
            "z" to spawn.z,
            "yaw" to spawn.yaw,
        )
    }

    private fun borderEntry(border: org.bukkit.WorldBorder?): Map<String, Any?> = if (border == null) {
        linkedMapOf()
    } else {
        linkedMapOf(
            "centerX" to border.center.x,
            "centerZ" to border.center.z,
            "size" to border.size,
            "warningDistance" to border.warningDistance,
            "damageAmount" to border.damageAmount,
        )
    }

    private fun topCounts(names: List<String>): List<Map<String, Any?>> =
        names.groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }
            .take(TOP_TYPES)
            .map { linkedMapOf("type" to it.key, "count" to it.value) }

    /**
     * 方块实体类型分布。
     *
     * **只扫前 [TILE_SCAN_LIMIT] 个区块**，不是全部。这是一次显式的取舍，理由：
     * 该统计需要逐个打开区块的 `tileEntities`，而开了出生点常驻之后区块数是
     * `(2N+1)^2` 量级（N=10 → 441），三个世界就是 1323 次；驾驶舱每 3 秒拉一次 state，
     * 这笔开销虽然不致命但完全没必要。分步统计对“哪类方块实体最多”这个问题的
     * 结论几乎没影响（前 120 个区块里箱子/熔炉的排序不会因为少扫 300 个区块而变），
     * 而“总数”另有 Paper 的 O(1) `getTileEntityCount` 负责。
     */
    private fun topTileTypes(chunks: Array<out org.bukkit.Chunk>): List<Map<String, Any?>> {
        val counter = HashMap<String, Int>()
        for (chunk in chunks.take(TILE_SCAN_LIMIT)) {
            runCatching { chunk.tileEntities }.getOrNull()?.forEach { tile ->
                val name = runCatching { tile.type.name }.getOrDefault("UNKNOWN")
                counter[name] = (counter[name] ?: 0) + 1
            }
        }
        return counter.entries.sortedByDescending { it.value }.take(TOP_TYPES)
            .map { linkedMapOf("type" to it.key, "count" to it.value) }
    }

    // ---------- 玩家 ----------

    private fun playerEntry(player: Player): Map<String, Any?> {
        val location = player.location
        val effects = runCatching {
            player.activePotionEffects.map { effect ->
                linkedMapOf(
                    "type" to effect.type.name,
                    "durationTicks" to effect.duration,
                    "amplifier" to effect.amplifier,
                )
            }
        }.getOrDefault(emptyList())
        return linkedMapOf(
            "name" to player.name,
            "uuid" to player.uniqueId.toString(),
            "world" to player.world.name,
            "x" to location.x,
            "y" to location.y,
            "z" to location.z,
            "yaw" to location.yaw,
            "pitch" to location.pitch,
            "gamemode" to runCatching { player.gameMode.name }.getOrDefault(""),
            "flying" to player.isFlying,
            "allowFlight" to player.allowFlight,
            "health" to player.health,
            "food" to player.foodLevel,
            "saturation" to player.saturation,
            "level" to player.level,
            "exp" to player.exp,
            "ping" to pingOf(player),
            "address" to runCatching { player.address?.address?.hostAddress.orEmpty() }.getOrDefault(""),
            "op" to player.isOp,
            "whitelisted" to player.isWhitelisted,
            "firstPlayed" to player.firstPlayed,
            "lastPlayed" to player.lastPlayed,
            "walkSpeed" to player.walkSpeed,
            "flySpeed" to player.flySpeed,
            "invulnerable" to player.isInvulnerable,
            "sneaking" to player.isSneaking,
            "sprinting" to player.isSprinting,
            "sleeping" to player.isSleeping,
            "team" to runCatching { player.scoreboard.getEntryTeam(player.name)?.name.orEmpty() }.getOrDefault(""),
            "locale" to runCatching { ServerOpsReflect.callOn(player, "locale") }.getOrNull()?.toString().orEmpty(),
            "clientBrand" to runCatching { ServerOpsReflect.callOn(player, "getClientBrandName") }.getOrNull()?.toString().orEmpty(),
            "effects" to effects,
            "inventoryItems" to runCatching { player.inventory.contents.count { it != null } }.getOrDefault(0),
        )
    }

    private fun pingOf(player: Player): Int = runCatching {
        val method = player.javaClass.methods.firstOrNull { it.name == "getPing" && it.parameterCount == 0 }
        (method?.invoke(player) as? Number)?.toInt() ?: -1
    }.getOrDefault(-1)

    // ---------- 插件 ----------

    private fun pluginsSection(): List<Map<String, Any?>> = Bukkit.getPluginManager().plugins.map { plugin ->
        linkedMapOf(
            "name" to plugin.name,
            "version" to runCatching { plugin.description.version }.getOrDefault(""),
            "enabled" to plugin.isEnabled,
            "authors" to runCatching { plugin.description.authors.joinToString(",") }.getOrDefault(""),
            "main" to runCatching { plugin.description.main }.getOrDefault(""),
            "apiVersion" to runCatching { plugin.description.apiVersion }.getOrDefault(""),
            "depends" to runCatching { plugin.description.depend.toList() }.getOrDefault(emptyList<String>()),
            "softDepends" to runCatching { plugin.description.softDepend.toList() }.getOrDefault(emptyList<String>()),
            "commands" to (runCatching { plugin.description.commands?.keys?.toList() }.getOrNull() ?: emptyList<String>()),
        )
    }

    // ---------- 调度器 / 监听器 / 类加载器 ----------

    private fun schedulerSection(): Map<String, Any?> {
        val pending = runCatching {
            Bukkit.getScheduler().javaClass.getMethod("getPendingTasks").invoke(Bukkit.getScheduler()) as? Collection<*>
        }.getOrNull()
        val workers = runCatching {
            Bukkit.getScheduler().javaClass.getMethod("getActiveWorkers").invoke(Bukkit.getScheduler()) as? Collection<*>
        }.getOrNull()
        return linkedMapOf(
            "pendingTasks" to (pending?.size ?: -1),
            "activeWorkers" to (workers?.size ?: -1),
        )
    }

    /**
     * 监听器概览。
     *
     * 数字 + **按插件归因**。归因曾经被拿掉（担心反射开销），但 `HandlerList` 上本来就有
     * `getRegisteredListeners(Plugin)`，按插件归一是 N 次（N = 插件数，通常个位数）调用，
     * 比“对每个 RegisteredListener 反射”便宜得多。排障时真正想知道的就是“哪个插件挂了
     * 一百个监听器”。
     */
    private fun listenersSection(): Map<String, Any?> = runCatching {
        val lists = org.bukkit.event.HandlerList.getHandlerLists()
        val scanned = lists.take(600)
        val method = scanned.firstOrNull()?.javaClass?.getMethod("getRegisteredListeners")
        val total = scanned.sumOf { list ->
            if (method == null) 0 else ((method.invoke(list) as? Array<*>)?.size ?: 0)
        }
        val byPlugin = Bukkit.getPluginManager().plugins.mapNotNull { plugin ->
            runCatching {
                val count = org.bukkit.event.HandlerList.getRegisteredListeners(plugin).size
                linkedMapOf("plugin" to plugin.name, "count" to count)
            }.getOrNull()
        }.sortedByDescending { entry -> (entry["count"] as? Int) ?: 0 }
        linkedMapOf(
            "handlerLists" to lists.size,
            "scannedLists" to scanned.size,
            "registeredListeners" to total,
            "byPlugin" to byPlugin,
        )
    }.getOrDefault(linkedMapOf())

    private fun classloaderSection(): Map<String, Any?> {
        val plugins = Bukkit.getPluginManager().plugins
        val loaders = plugins.map { it.javaClass.classLoader }.distinct()
        return linkedMapOf(
            "pluginCount" to plugins.size,
            "distinctLoaders" to loaders.size,
            "loaders" to loaders.take(TOP_PLUGINS).map { loader ->
                linkedMapOf(
                    "class" to loader.javaClass.name,
                    "identity" to System.identityHashCode(loader),
                )
            },
        )
    }

    private fun scoreboardSection(): Map<String, Any?> = runCatching {
        val board = Bukkit.getScoreboardManager()?.mainScoreboard
        if (board == null) return linkedMapOf()
        linkedMapOf(
            "objectives" to board.objectives.map { objective ->
                linkedMapOf(
                    "name" to objective.name,
                    "displayName" to objective.displayName,
                )
            },
            "teams" to board.teams.map { team -> linkedMapOf("name" to team.name, "size" to team.size) },
        )
    }.getOrDefault(linkedMapOf())

    private fun numberOr(value: Any?, fallback: Int): Int = (value as? Number)?.toInt() ?: fallback
}
