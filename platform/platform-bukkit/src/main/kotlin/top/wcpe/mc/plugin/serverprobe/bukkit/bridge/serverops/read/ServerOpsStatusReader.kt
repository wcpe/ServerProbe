package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Server
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsRules
import top.wcpe.mc.plugin.serverprobe.bukkit.collector.TileEntityCounter
import top.wcpe.mc.plugin.serverprobe.bukkit.sampler.TickReflection
import java.lang.management.ManagementFactory

/**
 * `serverops` 的只读快照：服务器、世界、玩家、插件与白名单。
 *
 * ## 只读优先
 *
 * 与探针主体一致：这里只读，不改运行时；任何子项失败只降级那一项（`runCatching`），
 * 不拖垮整帧、不让调用方拿到 500。
 *
 * ## 必须主线程
 *
 * `Bukkit.getOnlinePlayers()` / `World.loadedChunks` 等须在主线程访问，调用方
 * （ServerOpsBusinessProvider）统一经 [ServerOpsMainThread] 切回主线程。
 */
internal object ServerOpsStatusReader {

    /** 面板展示的常用游戏规则（读取时只保留服务端实际返回值的项）。 */
    private val COMMON_GAMERULES = ServerOpsRules.NAMES

    /** 共享的游戏规则名单（写路径也用它，避免两处漂移）。 */
    fun ruleNames(): List<String> = COMMON_GAMERULES

    /** 服务器总览：版本、在线、TPS/MSPT、内存、世界与插件。 */
    fun status(): StatusResult = StatusResult(
        collectedAt = System.currentTimeMillis(),
        server = serverSection(),
        tick = tickSection(),
        jvm = jvmSection(),
        worlds = Bukkit.getWorlds().map { worldSummary(it) },
        plugins = pluginSection(),
    )

    /** 本服在线玩家明细。 */
    fun players(): PlayersResult {
        val online = Bukkit.getOnlinePlayers().map { player ->
            StatusPlayerEntry(
                name = player.name,
                uuid = player.uniqueId.toString(),
                world = player.world.name,
                gamemode = runCatching { player.gameMode.name }.getOrDefault(GameMode.SURVIVAL.name),
                op = runCatching { player.isOp }.getOrDefault(false),
                health = runCatching { player.health }.getOrDefault(0.0),
                food = runCatching { player.foodLevel }.getOrDefault(0),
                level = runCatching { player.level }.getOrDefault(0),
                ping = pingOf(player),
                address = runCatching { player.address?.address?.hostAddress.orEmpty() }.getOrDefault(""),
            )
        }
        return PlayersResult(
            total = online.size,
            max = runCatching { Bukkit.getServer().maxPlayers }.getOrDefault(-1),
            players = online,
        )
    }

    /** 各世界的游戏规则（只列本服真的支持的那些）。 */
    fun gamerules(): GamerulesResult = GamerulesResult(
        worlds = Bukkit.getWorlds().map { world ->
            WorldGamerules(
                world = world.name,
                rules = rulesOf(world),
            )
        },
    )

    /** 仅访问全局白名单和档案名。读取失败交给派发层报告，避免将故障显示为空名单。 */
    fun whitelist(readOnly: Boolean, server: Server = Bukkit.getServer()): WhitelistResult {
        val profiles = server.whitelistedPlayers
        val names = profiles.mapNotNull { it.name?.takeIf(String::isNotBlank) }.sorted()
        return WhitelistResult(
            enabled = server.hasWhitelist(),
            players = names,
            readOnly = readOnly,
            unresolvedCount = profiles.size - names.size,
        )
    }

    private fun serverSection(): StatusServerSection {
        val server = Bukkit.getServer()
        return StatusServerSection(
            name = runCatching { server.name }.getOrDefault(""),
            version = runCatching { server.version }.getOrDefault(""),
            bukkitVersion = runCatching { server.bukkitVersion }.getOrDefault(""),
            motd = runCatching { server.motd }.getOrDefault(""),
            port = runCatching { server.port }.getOrDefault(-1),
            ip = runCatching { server.ip }.getOrDefault(""),
            onlinePlayers = Bukkit.getOnlinePlayers().size,
            maxPlayers = runCatching { server.maxPlayers }.getOrDefault(-1),
            onlineMode = runCatching { server.onlineMode }.getOrDefault(false),
            whitelistEnabled = runCatching { server.hasWhitelist() }.getOrDefault(false),
            allowNether = runCatching { server.allowNether }.getOrDefault(false),
            allowEnd = runCatching { server.allowEnd }.getOrDefault(false),
            viewDistance = runCatching { server.viewDistance }.getOrDefault(-1),
            defaultGamemode = runCatching { server.defaultGameMode.name }.getOrDefault(""),
            uptimeMs = runCatching { ManagementFactory.getRuntimeMXBean().uptime }.getOrDefault(0L),
        )
    }

    private fun tickSection(): TickSection {
        val tps = paperTps()
        val mspt = paperMspt()
        return TickSection(
            tps1 = tps?.getOrNull(0)?.coerceAtMost(99.0) ?: -1.0,
            tps5 = tps?.getOrNull(1)?.coerceAtMost(99.0) ?: -1.0,
            tps15 = tps?.getOrNull(2)?.coerceAtMost(99.0) ?: -1.0,
            mspt = mspt ?: -1.0,
            available = tps != null || mspt != null,
        )
    }

    private fun jvmSection(): StatusJvmSection {
        val runtime = Runtime.getRuntime()
        val bean = runCatching { ManagementFactory.getRuntimeMXBean() }.getOrNull()
        return StatusJvmSection(
            heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024,
            heapMaxMb = runtime.maxMemory() / 1024 / 1024,
            threads = runCatching { ManagementFactory.getThreadMXBean().threadCount }.getOrDefault(-1),
            pid = pidOf(bean),
            javaVersion = System.getProperty("java.version").orEmpty(),
            os = System.getProperty("os.name").orEmpty(),
        )
    }

    /** 一次读取区块数组，区块数与方块实体数来自同一份列表。 */
    internal fun worldSummary(world: World): WorldSummary {
        val chunks = runCatching { world.loadedChunks }.getOrNull()
        return WorldSummary(
            name = world.name,
            environment = runCatching { world.environment.name }.getOrDefault(""),
            difficulty = runCatching { world.difficulty.name }.getOrDefault(""),
            pvp = runCatching { world.pvp }.getOrDefault(false),
            players = runCatching { world.players.size }.getOrDefault(-1),
            loadedChunks = chunks?.size ?: -1,
            entities = runCatching { world.entities.size }.getOrDefault(-1),
            tileEntities = chunks?.let { runCatching { TileEntityCounter().count(it) }.getOrDefault(-1) } ?: -1,
            time = runCatching { world.time }.getOrDefault(0L),
            fullTime = runCatching { world.fullTime }.getOrDefault(0L),
            storm = runCatching { world.hasStorm() }.getOrDefault(false),
            thundering = runCatching { world.isThundering }.getOrDefault(false),
            autoSave = runCatching { world.isAutoSave }.getOrDefault(false),
            seed = runCatching { world.seed }.getOrDefault(0L),
        )
    }

    private fun pluginSection(): PluginSection {
        val plugins = Bukkit.getPluginManager().plugins.map { plugin ->
            PluginSummary(
                name = plugin.name,
                version = runCatching { plugin.description.version }.getOrDefault(""),
                enabled = plugin.isEnabled,
                authors = runCatching { plugin.description.authors.joinToString(",") }.getOrDefault(""),
            )
        }
        return PluginSection(
            total = plugins.size,
            // 强类型化后直接读字段排序——原先 `it["name"].toString()` 是典型的进程内反读。
            items = plugins.sortedBy { it.name.lowercase() },
        )
    }

    @Suppress("DEPRECATION") // getGameRuleValue/setGameRuleValue 是跨版本可用的那对 API
    private fun rulesOf(world: World): Map<String, String> {
        val rules = linkedMapOf<String, String>()
        for (rule in COMMON_GAMERULES) {
            val value = runCatching { world.getGameRuleValue(rule) }.getOrNull()
            if (!value.isNullOrBlank()) rules[rule] = value
        }
        return rules
    }

    /** JVM 进程号（Java 8 没有 `RuntimeMXBean#getPid`，从 name 的 `pid@host` 取）。 */
    private fun pidOf(bean: java.lang.management.RuntimeMXBean?): Long =
        runCatching { bean?.name?.substringBefore('@')?.toLong() }.getOrNull() ?: -1L

    /** Paper 的 TPS；非 Paper 返回 null（不伪造数字）。静态通路经 TickReflection 一次性熔断分发，零反射。 */
    private fun paperTps(): DoubleArray? = TickReflection.paperTps()

    /** Paper 的平均 tick 耗时（毫秒）；不支持时返回 null。同上静态通路。 */
    private fun paperMspt(): Double? = TickReflection.paperAverageTickTimeMs()

    /** 玩家延迟（Paper `Player#getPing`）；不支持时返回 -1。 */
    private fun pingOf(player: org.bukkit.entity.Player): Int = runCatching { player.ping }.getOrDefault(-1)
}

/*
 * 返回结构强类型化（替代原先的 `linkedMapOf` 拼装）：
 * 字段名与线上 JSON 键逐字一致，序列化字节不变；键集合编译期固定，按强类型规范必须 data class。
 * `rules` 等键名运行期才确定的自由映射保留 Map——键是数据给的，不是结构。
 */

/** `status` 动作的返回。 */
internal data class StatusResult(
    val collectedAt: Long,
    val server: StatusServerSection,
    val tick: TickSection,
    val jvm: StatusJvmSection,
    val worlds: List<WorldSummary>,
    val plugins: PluginSection,
)

/**
 * TPS/MSPT 分区。
 *
 * `status`（本文件）与 `state`（[ServerOpsRuntimeReader]）的 `tick` 键集合完全一致
 * （tps1/tps5/tps15/mspt/available，类型也一致），按强类型规范共享同一个类型，不各自复制。
 */
internal data class TickSection(
    val tps1: Double,
    val tps5: Double,
    val tps15: Double,
    val mspt: Double,
    val available: Boolean,
)

/** `status` 的服务器分区（与 `state` 的 server 键集不同：这里是 `whitelistEnabled`，那边是 `whitelist`）。 */
internal data class StatusServerSection(
    val name: String,
    val version: String,
    val bukkitVersion: String,
    val motd: String,
    val port: Int,
    val ip: String,
    val onlinePlayers: Int,
    val maxPlayers: Int,
    val onlineMode: Boolean,
    val whitelistEnabled: Boolean,
    val allowNether: Boolean,
    val allowEnd: Boolean,
    val viewDistance: Int,
    val defaultGamemode: String,
    val uptimeMs: Long,
)

/** `status` 的 JVM 简版分区（只有总览卡片需要的六项）。 */
internal data class StatusJvmSection(
    val heapUsedMb: Long,
    val heapMaxMb: Long,
    val threads: Int,
    val pid: Long,
    val javaVersion: String,
    val os: String,
)

/** 单个世界的总览行。 */
internal data class WorldSummary(
    val name: String,
    val environment: String,
    val difficulty: String,
    val pvp: Boolean,
    val players: Int,
    val loadedChunks: Int,
    val entities: Int,
    val tileEntities: Int,
    val time: Long,
    val fullTime: Long,
    val storm: Boolean,
    val thundering: Boolean,
    val autoSave: Boolean,
    val seed: Long,
)

/** `status` 的插件分区。 */
internal data class PluginSection(
    val total: Int,
    val items: List<PluginSummary>,
)

/** 单个插件的总览行（与 `state` 的插件明细键集不同，不合并）。 */
internal data class PluginSummary(
    val name: String,
    val version: String,
    val enabled: Boolean,
    val authors: String,
)

/** `players` 动作的返回。 */
internal data class PlayersResult(
    val total: Int,
    val max: Int,
    val players: List<StatusPlayerEntry>,
)

/** 在线玩家的总览行（与 `state`/`player.detail` 的完整玩家键集不同，不合并）。 */
internal data class StatusPlayerEntry(
    val name: String,
    val uuid: String,
    val world: String,
    val gamemode: String,
    val op: Boolean,
    val health: Double,
    val food: Int,
    val level: Int,
    val ping: Int,
    val address: String,
)

/** `gamerules` 动作的返回。 */
internal data class GamerulesResult(
    val worlds: List<WorldGamerules>,
)

/**
 * 单个世界的游戏规则。
 *
 * [rules] 保留 `Map`：键是游戏规则名，运行期由服务端枚举决定——这是
 * 「键是数据」的合法映射，不是结构。
 */
internal data class WorldGamerules(
    val world: String,
    val rules: Map<String, String>,
)

/** `whitelist` 动作的返回。 */
internal data class WhitelistResult(
    val enabled: Boolean,
    val players: List<String>,
    val readOnly: Boolean,
    val unresolvedCount: Int,
)
