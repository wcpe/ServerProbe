package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.entity.Player
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsRules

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

    /**
     * 全量快照。
     *
     * 各分区字段类型为 `Any`：成功时是各自的强类型 data class，采集失败时是
     * [SectionError]（多态降级位）。序列化按运行时类型逐字段反射，两种形态的字节
     * 都与原手工 Map 一致。
     */
    fun state(): RuntimeState = RuntimeState(
        collectedAt = System.currentTimeMillis(),
        server = section { serverSection() },
        tick = section { tickSection() },
        jvm = section { ServerOpsJvmReader.snapshot() },
        worlds = section { Bukkit.getWorlds().map { world -> section { worldEntry(world) } } },
        players = section { Bukkit.getOnlinePlayers().map { player -> section { playerEntry(player) } } },
        plugins = section { pluginsSection() },
        scheduler = section { schedulerSection() },
        listeners = section { listenersSection() },
        classloader = section { classloaderSection() },
        scoreboard = section { scoreboardSection() },
    )

    /**
     * 单个玩家的完整详情（面板点开某个玩家时用）。
     *
     * 返回类型 `Any` 与分区同理：成功是 [RuntimePlayerEntry]，失败是 [SectionError]。
     */
    fun playerDetail(name: String): Any {
        val player = Bukkit.getPlayerExact(name) ?: throw ServerOpsFailure.noKey(name + " 不在本服在线")
        return runCatching { playerEntry(player) }
            .getOrElse { SectionError(it.message ?: "采集失败") }
    }

    /** 分区降级位：成功为强类型 data class，失败为 [SectionError]——两种形态序列化字节与原 Map 一致。 */
    private inline fun section(block: () -> Any?): Any =
        runCatching(block).getOrElse { SectionError(it.message ?: "采集失败") } ?: SectionError("采集失败")

    // ---------- 服务器 ----------

    private fun serverSection(): RuntimeServerSection {
        val server = Bukkit.getServer()
        return RuntimeServerSection(
            name = runCatching { server.name }.getOrDefault(""),
            version = runCatching { server.version }.getOrDefault(""),
            bukkitVersion = runCatching { server.bukkitVersion }.getOrDefault(""),
            motd = runCatching { server.motd }.getOrDefault(""),
            port = runCatching { server.port }.getOrDefault(-1),
            ip = runCatching { server.ip }.getOrDefault(""),
            onlinePlayers = Bukkit.getOnlinePlayers().size,
            maxPlayers = runCatching { server.maxPlayers }.getOrDefault(-1),
            onlineMode = runCatching { server.onlineMode }.getOrDefault(false),
            whitelist = runCatching { server.hasWhitelist() }.getOrDefault(false),
            defaultGamemode = runCatching { server.defaultGameMode.name }.getOrDefault(""),
            viewDistance = runCatching { server.viewDistance }.getOrDefault(-1),
            simulationDistance = numberOr(ServerOpsReflect.call("getSimulationDistance"), -1),
            idleTimeout = numberOr(ServerOpsReflect.call("getIdleTimeout"), -1),
            allowNether = runCatching { server.allowNether }.getOrDefault(false),
            allowEnd = runCatching { server.allowEnd }.getOrDefault(false),
            connectionThrottle = runCatching { server.connectionThrottle }.getOrDefault(-1),
            spawnRadius = runCatching { Bukkit.getSpawnRadius() }.getOrDefault(-1),
            uptimeMs = runCatching { java.lang.management.ManagementFactory.getRuntimeMXBean().uptime }.getOrDefault(0L),
            hasWhitelistPermission = true,
        )
    }

    private fun tickSection(): TickSection {
        val tps = ServerOpsReflect.call("getTPS") as? DoubleArray
        val mspt = ServerOpsReflect.call("getAverageTickTime") as? Number
        return TickSection(
            tps1 = tps?.getOrNull(0)?.coerceAtMost(99.0) ?: -1.0,
            tps5 = tps?.getOrNull(1)?.coerceAtMost(99.0) ?: -1.0,
            tps15 = tps?.getOrNull(2)?.coerceAtMost(99.0) ?: -1.0,
            mspt = mspt?.toDouble() ?: -1.0,
            available = tps != null || mspt != null,
        )
    }

    // ---------- 世界 ----------

    private fun worldEntry(world: World): RuntimeWorldEntry {
        val chunks = runCatching { world.loadedChunks }.getOrDefault(emptyArray())
        val entities = runCatching { world.entities }.getOrDefault(emptyList())
        val rules = linkedMapOf<String, String>()
        for (rule in ServerOpsRules.NAMES) {
            val value = runCatching { world.getGameRuleValue(rule) }.getOrNull()
            if (!value.isNullOrBlank()) rules[rule] = value
        }
        val border = runCatching { world.worldBorder }.getOrNull()
        val spawn = runCatching { world.spawnLocation }.getOrNull()
        return RuntimeWorldEntry(
            name = world.name,
            uuid = runCatching { world.uid.toString() }.getOrDefault(""),
            environment = runCatching { world.environment.name }.getOrDefault(""),
            difficulty = runCatching { world.difficulty.name }.getOrDefault(""),
            pvp = runCatching { world.pvp }.getOrDefault(false),
            autoSave = runCatching { world.isAutoSave }.getOrDefault(false),
            allowMonsters = world.allowMonsters,
            allowAnimals = world.allowAnimals,
            keepSpawnInMemory = runCatching { world.keepSpawnInMemory }.getOrNull() ?: false,
            time = runCatching { world.time }.getOrDefault(0L),
            fullTime = runCatching { world.fullTime }.getOrDefault(0L),
            storm = runCatching { world.hasStorm() }.getOrDefault(false),
            thundering = runCatching { world.isThundering }.getOrDefault(false),
            seed = runCatching { world.seed }.getOrDefault(0L),
            minHeight = numberOr(ServerOpsReflect.callOn(world, "getMinHeight"), 0),
            maxHeight = numberOr(ServerOpsReflect.callOn(world, "getMaxHeight"), 0),
            players = runCatching { world.players.map { it.name } }.getOrDefault(emptyList()),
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
             * （`tickingChunks`，反射取 `getChunkCount`；非 Paper 为 -1）。
             */
            loadedChunks = chunks.size,
            tickingChunks = numberOr(ServerOpsReflect.callOn(world, "getChunkCount"), -1),
            residentChunks = residentChunkCount(world),
            entities = entities.size,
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
            tileEntities = (ServerOpsReflect.callOn(world, "getTileEntityCount") as? Number)?.toInt()
                ?: chunks.sumOf { chunk -> runCatching { chunk.tileEntities.size }.getOrDefault(0) },
            entityTypes = topCounts(entities.map { it.type.name }),
            tileEntityTypes = topTileTypes(chunks),
            gamerules = rules,
            spawn = spawnEntry(spawn),
            border = borderEntry(border),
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

    /**
     * 出生点坐标；读不到时返回空 Map——`{}` 是原契约里的「缺位哨兵」
     * （区别于键缺失），故该字段保持 `Any` 多态，字节不变。
     */
    private fun spawnEntry(spawn: org.bukkit.Location?): Any = if (spawn == null) {
        emptyMap<String, Any?>()
    } else {
        SpawnPointEntry(
            x = spawn.x,
            y = spawn.y,
            z = spawn.z,
            yaw = spawn.yaw,
        )
    }

    /** 世界边界；与 [spawnEntry] 同理，缺位哨兵为空对象 `{}`。 */
    private fun borderEntry(border: org.bukkit.WorldBorder?): Any = if (border == null) {
        emptyMap<String, Any?>()
    } else {
        WorldBorderEntry(
            centerX = border.center.x,
            centerZ = border.center.z,
            size = border.size,
            warningDistance = border.warningDistance,
            damageAmount = border.damageAmount,
        )
    }

    private fun topCounts(names: List<String>): List<TypeCount> =
        names.groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }
            .take(TOP_TYPES)
            .map { TypeCount(type = it.key, count = it.value) }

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
    private fun topTileTypes(chunks: Array<out org.bukkit.Chunk>): List<TypeCount> {
        val counter = HashMap<String, Int>()
        for (chunk in chunks.take(TILE_SCAN_LIMIT)) {
            runCatching { chunk.tileEntities }.getOrNull()?.forEach { tile ->
                val name = runCatching { tile.type.name }.getOrDefault("UNKNOWN")
                counter[name] = (counter[name] ?: 0) + 1
            }
        }
        return counter.entries.sortedByDescending { it.value }.take(TOP_TYPES)
            .map { TypeCount(type = it.key, count = it.value) }
    }

    // ---------- 玩家 ----------

    private fun playerEntry(player: Player): RuntimePlayerEntry {
        val location = player.location
        val effects = runCatching {
            player.activePotionEffects.map { effect ->
                PotionEffectEntry(
                    type = effect.type.name,
                    durationTicks = effect.duration,
                    amplifier = effect.amplifier,
                )
            }
        }.getOrDefault(emptyList())
        return RuntimePlayerEntry(
            name = player.name,
            uuid = player.uniqueId.toString(),
            world = player.world.name,
            x = location.x,
            y = location.y,
            z = location.z,
            yaw = location.yaw,
            pitch = location.pitch,
            gamemode = runCatching { player.gameMode.name }.getOrDefault(""),
            flying = player.isFlying,
            allowFlight = player.allowFlight,
            health = player.health,
            food = player.foodLevel,
            saturation = player.saturation,
            level = player.level,
            exp = player.exp,
            ping = pingOf(player),
            address = runCatching { player.address?.address?.hostAddress.orEmpty() }.getOrDefault(""),
            op = player.isOp,
            whitelisted = player.isWhitelisted,
            firstPlayed = player.firstPlayed,
            lastPlayed = player.lastPlayed,
            walkSpeed = player.walkSpeed,
            flySpeed = player.flySpeed,
            invulnerable = player.isInvulnerable,
            sneaking = player.isSneaking,
            sprinting = player.isSprinting,
            sleeping = player.isSleeping,
            team = runCatching { player.scoreboard.getEntryTeam(player.name)?.name.orEmpty() }.getOrDefault(""),
            locale = runCatching { ServerOpsReflect.callOn(player, "locale") }.getOrNull()?.toString().orEmpty(),
            clientBrand = runCatching { ServerOpsReflect.callOn(player, "getClientBrandName") }.getOrNull()?.toString().orEmpty(),
            effects = effects,
            inventoryItems = runCatching { player.inventory.contents.count { it != null } }.getOrDefault(0),
        )
    }

    private fun pingOf(player: Player): Int = runCatching { player.ping }.getOrDefault(-1)

    // ---------- 插件 ----------

    private fun pluginsSection(): List<RuntimePluginEntry> = Bukkit.getPluginManager().plugins.map { plugin ->
        RuntimePluginEntry(
            name = plugin.name,
            version = runCatching { plugin.description.version }.getOrDefault(""),
            enabled = plugin.isEnabled,
            authors = runCatching { plugin.description.authors.joinToString(",") }.getOrDefault(""),
            main = runCatching { plugin.description.main }.getOrDefault(""),
            // apiVersion 本身可空（插件未声明时就是 null，不是异常）：异常降级为 ""、
            // 未声明保留 null，与原 Map `runCatching{}.getOrDefault("")` 的语义逐字一致。
            apiVersion = runCatching { plugin.description.apiVersion }.getOrElse { "" },
            depends = runCatching { plugin.description.depend.toList() }.getOrDefault(emptyList()),
            softDepends = runCatching { plugin.description.softDepend.toList() }.getOrDefault(emptyList()),
            commands = runCatching { plugin.description.commands?.keys?.toList() }.getOrNull() ?: emptyList(),
        )
    }

    // ---------- 调度器 / 监听器 / 类加载器 ----------

    private fun schedulerSection(): SchedulerSection {
        val pending = runCatching { Bukkit.getScheduler().pendingTasks }.getOrNull()
        val workers = runCatching { Bukkit.getScheduler().activeWorkers }.getOrNull()
        return SchedulerSection(
            pendingTasks = pending?.size ?: -1,
            activeWorkers = workers?.size ?: -1,
        )
    }

    /**
     * 监听器概览。
     *
     * 数字 + **按插件归因**。归因曾经被拿掉（担心反射开销），但 `HandlerList` 上本来就有
     * `getRegisteredListeners(Plugin)`，按插件归一是 N 次（N = 插件数，通常个位数）调用，
     * 比“对每个 RegisteredListener 反射”便宜得多。排障时真正想知道的就是“哪个插件挂了
     * 一百个监听器”。
     *
     * 返回 `Any`：整体失败时维持原契约的空对象 `{}` 哨兵（区别于键缺失）。
     */
    private fun listenersSection(): Any = runCatching<Any> {
        val lists = org.bukkit.event.HandlerList.getHandlerLists()
        val scanned = lists.take(600)
        val total = scanned.sumOf { list -> runCatching { list.registeredListeners.size }.getOrDefault(0) }
        val byPlugin = Bukkit.getPluginManager().plugins.mapNotNull { plugin ->
            runCatching {
                val count = org.bukkit.event.HandlerList.getRegisteredListeners(plugin).size
                ListenerPluginCount(plugin = plugin.name, count = count)
            }.getOrNull()
            // 强类型化后直接读字段排序——原先 `(entry["count"] as? Int) ?: 0` 是典型的进程内反读。
        }.sortedByDescending { it.count }
        ListenersSection(
            handlerLists = lists.size,
            scannedLists = scanned.size,
            registeredListeners = total,
            byPlugin = byPlugin,
        )
    }.getOrElse { emptyMap<String, Any?>() }

    private fun classloaderSection(): ClassloaderSection {
        val plugins = Bukkit.getPluginManager().plugins
        val loaders = plugins.map { it.javaClass.classLoader }.distinct()
        return ClassloaderSection(
            pluginCount = plugins.size,
            distinctLoaders = loaders.size,
            loaders = loaders.take(TOP_PLUGINS).map { loader ->
                ClassloaderEntry(
                    `class` = loader.javaClass.name,
                    identity = System.identityHashCode(loader),
                )
            },
        )
    }

    /** 计分板概览；与 [listenersSection] 同理，整体失败时维持空对象 `{}` 哨兵。 */
    private fun scoreboardSection(): Any = runCatching<Any> {
        val board = Bukkit.getScoreboardManager()?.mainScoreboard
        if (board == null) return emptyMap<String, Any?>()
        ScoreboardSection(
            objectives = board.objectives.map { objective ->
                ScoreboardObjectiveEntry(
                    name = objective.name,
                    displayName = objective.displayName,
                )
            },
            teams = board.teams.map { team -> ScoreboardTeamEntry(name = team.name, size = team.size) },
        )
    }.getOrElse { emptyMap<String, Any?>() }

    private fun numberOr(value: Any?, fallback: Int): Int = (value as? Number)?.toInt() ?: fallback
}

/*
 * 返回结构强类型化（替代原先的 `linkedMapOf` 拼装）：
 * 字段名与线上 JSON 键逐字一致，序列化字节不变；键集合编译期固定，按强类型规范必须 data class。
 * `gamerules` 保留 Map：键是游戏规则名，运行期由服务端枚举决定——「键是数据」的合法映射。
 */

/** 分区采集失败的降级位；序列化为 `{"error":"..."}`，与原 error map 字节一致。 */
internal data class SectionError(
    val error: String,
)

/**
 * `state` 动作的返回。
 *
 * 分区字段类型为 `Any`（多态降级位）：成功是各自的 data class（`worlds`/`players`
 * 为 `List`，元素本身也可能是 [SectionError]），失败是 [SectionError]。
 */
internal data class RuntimeState(
    val collectedAt: Long,
    val server: Any,
    val tick: Any,
    val jvm: Any,
    val worlds: Any,
    val players: Any,
    val plugins: Any,
    val scheduler: Any,
    val listeners: Any,
    val classloader: Any,
    val scoreboard: Any,
)

/**
 * 类型计数行（`{"type":..., "count":...}`）。
 *
 * `state` 的实体/方块实体类型分布与 `entity.detail` 的分组键集完全一致，
 * 按强类型规范共享同一个类型（[ServerOpsIntrospect] 也用它）。
 */
internal data class TypeCount(
    val type: String,
    val count: Int,
)

/** `state` 的服务器分区（与 `status` 的 server 键集不同：这里是 `whitelist` 且字段更多）。 */
internal data class RuntimeServerSection(
    val name: String,
    val version: String,
    val bukkitVersion: String,
    val motd: String,
    val port: Int,
    val ip: String,
    val onlinePlayers: Int,
    val maxPlayers: Int,
    val onlineMode: Boolean,
    val whitelist: Boolean,
    val defaultGamemode: String,
    val viewDistance: Int,
    val simulationDistance: Int,
    val idleTimeout: Int,
    val allowNether: Boolean,
    val allowEnd: Boolean,
    /** Bukkit 的 connectionThrottle 是 long（毫秒），原 Map 里装的就是 Long，保持类型一致。 */
    val connectionThrottle: Long,
    val spawnRadius: Int,
    val uptimeMs: Long,
    val hasWhitelistPermission: Boolean,
)

/** `state` 中单个世界的完整条目。 */
internal data class RuntimeWorldEntry(
    val name: String,
    val uuid: String,
    val environment: String,
    val difficulty: String,
    val pvp: Boolean,
    val autoSave: Boolean,
    val allowMonsters: Boolean,
    val allowAnimals: Boolean,
    val keepSpawnInMemory: Boolean,
    val time: Long,
    val fullTime: Long,
    val storm: Boolean,
    val thundering: Boolean,
    val seed: Long,
    val minHeight: Int,
    val maxHeight: Int,
    val players: List<String>,
    val loadedChunks: Int,
    val tickingChunks: Int,
    val residentChunks: Int,
    val entities: Int,
    val tileEntities: Int,
    val entityTypes: List<TypeCount>,
    val tileEntityTypes: List<TypeCount>,
    /** 键是游戏规则名（运行期枚举），合法的自由映射。 */
    val gamerules: Map<String, String>,
    /** 多态位：[SpawnPointEntry] 或空对象 `{}` 哨兵。 */
    val spawn: Any,
    /** 多态位：[WorldBorderEntry] 或空对象 `{}` 哨兵。 */
    val border: Any,
)

/** 出生点坐标（有数据时的形态；缺位时该字段为空对象 `{}`，见 [RuntimeWorldEntry.spawn]）。 */
internal data class SpawnPointEntry(
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float,
)

/** 世界边界（有数据时的形态；缺位时该字段为空对象 `{}`）。 */
internal data class WorldBorderEntry(
    val centerX: Double,
    val centerZ: Double,
    val size: Double,
    val warningDistance: Int,
    val damageAmount: Double,
)

/** `state`/`player.detail` 中单个玩家的完整条目。 */
internal data class RuntimePlayerEntry(
    val name: String,
    val uuid: String,
    val world: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float,
    val pitch: Float,
    val gamemode: String,
    val flying: Boolean,
    val allowFlight: Boolean,
    val health: Double,
    val food: Int,
    val saturation: Float,
    val level: Int,
    val exp: Float,
    val ping: Int,
    val address: String,
    val op: Boolean,
    val whitelisted: Boolean,
    val firstPlayed: Long,
    val lastPlayed: Long,
    val walkSpeed: Float,
    val flySpeed: Float,
    val invulnerable: Boolean,
    val sneaking: Boolean,
    val sprinting: Boolean,
    val sleeping: Boolean,
    val team: String,
    val locale: String,
    val clientBrand: String,
    val effects: List<PotionEffectEntry>,
    val inventoryItems: Int,
)

/** 单个药水效果。 */
internal data class PotionEffectEntry(
    val type: String,
    val durationTicks: Int,
    val amplifier: Int,
)

/** `state` 中单个插件的明细行（与 `status` 的总览行键集不同，不合并）。 */
internal data class RuntimePluginEntry(
    val name: String,
    val version: String,
    val enabled: Boolean,
    val authors: String,
    val main: String,
    /** 插件未声明 apiVersion 时为 null（与原 Map 的 null 键一致）。 */
    val apiVersion: String?,
    val depends: List<String>,
    val softDepends: List<String>,
    val commands: List<String>,
)

/** 调度器分区。 */
internal data class SchedulerSection(
    val pendingTasks: Int,
    val activeWorkers: Int,
)

/** 监听器分区（整体失败时该字段退化为空对象 `{}`，见 [ServerOpsRuntimeReader]）。 */
internal data class ListenersSection(
    val handlerLists: Int,
    val scannedLists: Int,
    val registeredListeners: Int,
    val byPlugin: List<ListenerPluginCount>,
)

/** 单个插件的监听器数。 */
internal data class ListenerPluginCount(
    val plugin: String,
    val count: Int,
)

/** 类加载器分区。 */
internal data class ClassloaderSection(
    val pluginCount: Int,
    val distinctLoaders: Int,
    val loaders: List<ClassloaderEntry>,
)

/** 单个插件类加载器。 */
internal data class ClassloaderEntry(
    /*
     * 键名必须是 `class`（线上契约）。Kotlin 里它是硬关键字，用反引号转义后字段名
     * 逐字就是 class，序列化反射取到的字段名与契约一致，无需任何重命名机制。
     */
    val `class`: String,
    val identity: Int,
)

/** 计分板概览分区（整体失败时该字段退化为空对象 `{}`）。 */
internal data class ScoreboardSection(
    val objectives: List<ScoreboardObjectiveEntry>,
    val teams: List<ScoreboardTeamEntry>,
)

/** 计分板 target 概览行。 */
internal data class ScoreboardObjectiveEntry(
    val name: String,
    val displayName: String,
)

/** 计分板队伍概览行。 */
internal data class ScoreboardTeamEntry(
    val name: String,
    val size: Int,
)
