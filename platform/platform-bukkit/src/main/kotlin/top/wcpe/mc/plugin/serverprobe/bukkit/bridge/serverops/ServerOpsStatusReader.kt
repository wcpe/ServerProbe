package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.World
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
 * （[ServerOpsBusinessProvider]）统一经 [ServerOpsMainThread] 切回主线程。
 */
internal object ServerOpsStatusReader {

    /** 面板展示的常用游戏规则（读取时只保留服务端实际返回值的项）。 */
    private val COMMON_GAMERULES = ServerOpsRules.NAMES

    /** 共享的游戏规则名单（写路径也用它，避免两处漂移）。 */
    fun ruleNames(): List<String> = COMMON_GAMERULES

    /** 服务器总览：版本、在线、TPS/MSPT、内存、世界与插件。 */
    fun status(): Map<String, Any?> = linkedMapOf(
        "collectedAt" to System.currentTimeMillis(),
        "server" to serverSection(),
        "tick" to tickSection(),
        "jvm" to jvmSection(),
        "worlds" to Bukkit.getWorlds().map { worldSummary(it) },
        "plugins" to pluginSection(),
    )

    /** 本服在线玩家明细。 */
    fun players(): Map<String, Any?> {
        val online = Bukkit.getOnlinePlayers().map { player ->
            linkedMapOf<String, Any?>(
                "name" to player.name,
                "uuid" to player.uniqueId.toString(),
                "world" to player.world.name,
                "gamemode" to runCatching { player.gameMode.name }.getOrDefault(GameMode.SURVIVAL.name),
                "op" to runCatching { player.isOp }.getOrDefault(false),
                "health" to runCatching { player.health }.getOrDefault(0.0),
                "food" to runCatching { player.foodLevel }.getOrDefault(0),
                "level" to runCatching { player.level }.getOrDefault(0),
                "ping" to pingOf(player.javaClass, player),
                "address" to runCatching { player.address?.address?.hostAddress.orEmpty() }.getOrDefault(""),
            )
        }
        return linkedMapOf(
            "total" to online.size,
            "max" to runCatching { Bukkit.getServer().maxPlayers }.getOrDefault(-1),
            "players" to online,
        )
    }

    /** 各世界的游戏规则（只列本服真的支持的那些）。 */
    fun gamerules(): Map<String, Any?> = linkedMapOf(
        "worlds" to Bukkit.getWorlds().map { world ->
            linkedMapOf<String, Any?>(
                "world" to world.name,
                "rules" to rulesOf(world),
            )
        },
    )

    /** 白名单状态与名单。 */
    fun whitelist(): Map<String, Any?> = linkedMapOf(
        "enabled" to runCatching { Bukkit.hasWhitelist() }.getOrDefault(false),
        "players" to runCatching { Bukkit.getWhitelistedPlayers().map { it.name.orEmpty() }.filter { it.isNotEmpty() } }
            .getOrDefault(emptyList()),
    )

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
            "whitelistEnabled" to runCatching { server.hasWhitelist() }.getOrDefault(false),
            "allowNether" to runCatching { server.allowNether }.getOrDefault(false),
            "allowEnd" to runCatching { server.allowEnd }.getOrDefault(false),
            "viewDistance" to runCatching { server.viewDistance }.getOrDefault(-1),
            "defaultGamemode" to runCatching { server.defaultGameMode.name }.getOrDefault(""),
            "uptimeMs" to runCatching { ManagementFactory.getRuntimeMXBean().uptime }.getOrDefault(0L),
        )
    }

    private fun tickSection(): Map<String, Any?> {
        val tps = paperTps()
        val mspt = paperMspt()
        return linkedMapOf(
            "tps1" to (tps?.getOrNull(0)?.coerceAtMost(99.0) ?: -1.0),
            "tps5" to (tps?.getOrNull(1)?.coerceAtMost(99.0) ?: -1.0),
            "tps15" to (tps?.getOrNull(2)?.coerceAtMost(99.0) ?: -1.0),
            "mspt" to (mspt ?: -1.0),
            "available" to (tps != null || mspt != null),
        )
    }

    private fun jvmSection(): Map<String, Any?> {
        val runtime = Runtime.getRuntime()
        val bean = runCatching { ManagementFactory.getRuntimeMXBean() }.getOrNull()
        return linkedMapOf(
            "heapUsedMb" to (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024,
            "heapMaxMb" to runtime.maxMemory() / 1024 / 1024,
            "threads" to runCatching { ManagementFactory.getThreadMXBean().threadCount }.getOrDefault(-1),
            "pid" to pidOf(bean),
            "javaVersion" to System.getProperty("java.version").orEmpty(),
            "os" to System.getProperty("os.name").orEmpty(),
        )
    }

    private fun worldSummary(world: World): Map<String, Any?> = linkedMapOf(
        "name" to world.name,
        "environment" to runCatching { world.environment.name }.getOrDefault(""),
        "difficulty" to runCatching { world.difficulty.name }.getOrDefault(""),
        "pvp" to runCatching { world.pvp }.getOrDefault(false),
        "players" to runCatching { world.players.size }.getOrDefault(-1),
        "loadedChunks" to runCatching { world.loadedChunks.size }.getOrDefault(-1),
        "entities" to runCatching { world.entities.size }.getOrDefault(-1),
        "tileEntities" to runCatching { world.loadedChunks.sumOf { chunk -> chunk.tileEntities.size } }.getOrDefault(-1),
        "time" to runCatching { world.time }.getOrDefault(0L),
        "fullTime" to runCatching { world.fullTime }.getOrDefault(0L),
        "storm" to runCatching { world.hasStorm() }.getOrDefault(false),
        "thundering" to runCatching { world.isThundering }.getOrDefault(false),
        "autoSave" to runCatching { world.isAutoSave }.getOrDefault(false),
        "seed" to runCatching { world.seed }.getOrDefault(0L),
    )

    private fun pluginSection(): Map<String, Any?> {
        val plugins = Bukkit.getPluginManager().plugins.map { plugin ->
            linkedMapOf<String, Any?>(
                "name" to plugin.name,
                "version" to runCatching { plugin.description.version }.getOrDefault(""),
                "enabled" to plugin.isEnabled,
                "authors" to runCatching { plugin.description.authors.joinToString(",") }.getOrDefault(""),
            )
        }
        return linkedMapOf(
            "total" to plugins.size,
            "items" to plugins.sortedBy { it["name"].toString().lowercase() },
        )
    }

    @Suppress("DEPRECATION") // getGameRuleValue/setGameRuleValue 是跨版本可用的那对 API
    private fun rulesOf(world: World): Map<String, Any?> {
        val rules = linkedMapOf<String, Any?>()
        for (rule in COMMON_GAMERULES) {
            val value = runCatching { world.getGameRuleValue(rule) }.getOrNull()
            if (!value.isNullOrBlank()) rules[rule] = value
        }
        return rules
    }

    /** JVM 进程号（Java 8 没有 `RuntimeMXBean#getPid`，从 name 的 `pid@host` 取）。 */
    private fun pidOf(bean: java.lang.management.RuntimeMXBean?): Long =
        runCatching { bean?.name?.substringBefore('@')?.toLong() }.getOrNull() ?: -1L

    /** Paper 的 TPS；非 Paper 返回 null（不伪造数字）。 */
    private fun paperTps(): DoubleArray? = runCatching {
        val method = Bukkit.getServer().javaClass.methods.firstOrNull { it.name == "getTPS" && it.parameterCount == 0 }
        method?.invoke(Bukkit.getServer()) as? DoubleArray
    }.getOrNull()

    /** Paper 的平均 tick 耗时（毫秒）；不支持时返回 null。 */
    private fun paperMspt(): Double? = runCatching {
        val method = Bukkit.getServer().javaClass.methods.firstOrNull {
            it.name == "getAverageTickTime" && it.parameterCount == 0
        }
        (method?.invoke(Bukkit.getServer()) as? Number)?.toDouble()
    }.getOrNull()

    /** 玩家延迟（Paper `Player#getPing`）；不支持时返回 -1。 */
    private fun pingOf(type: Class<*>, player: Any): Int = runCatching {
        val method = type.methods.firstOrNull { it.name == "getPing" && it.parameterCount == 0 }
        (method?.invoke(player) as? Number)?.toInt() ?: -1
    }.getOrDefault(-1)
}
