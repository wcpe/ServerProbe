package top.wcpe.mc.plugin.serverprobe.bukkit.bridge

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.event.HandlerList
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.WorldRegionStats
import top.wcpe.mc.plugin.serverprobe.core.bridge.ServerStateSupport
import top.wcpe.mc.plugin.serverprobe.core.json.Json

/**
 * Bukkit 子服全量状态采集器(JianManager ADR-016 探针侧)。
 *
 * 为「服务器状态」按需查询([BukkitBridgeCommandHandler] 的 `query_state`动作)采集本子服的全量内部状态,
 * 编码为单行 JSON 经 command_result.output 回传给 Worker(再透传前端)。覆盖面:
 * - **server**:版本 / Bukkit 版本 / MOTD / 视距 / 在线·最大人数 / 白名单·在线模式 / 难度 / 插件清单(有界)。
 * - **worlds**:每个世界 名/环境/已加载区块/实体/方块实体/玩家数/难度(有界)。
 * - **jvm**:经 core [ServerStateSupport.jvmSnapshot](MXBean,平台无关)。
 * - **classloader**(重点):类加载计数 + 各插件类加载器层级链(经 core 工具,**不枚举类**)。
 * - **scheduler**:待执行任务数 / 活跃 worker 数。
 * - **listeners**:已注册监听器条目数摘要(经 [HandlerList],有界)。
 *
 * ## 非侵入(PRD 验收:绝不拖慢服务器)
 * - 需要主线程的只读数据(世界/区块/实体/插件/调度器/监听器)由调用方([BukkitBridgeCommandHandler])
 *   经 `submit(async=false)` + 限时锁存在主线程**快照**;本采集器只做一次性只读读取,不持锁、不阻塞 tick。
 * - JVM / classloader 计数经 MXBean,**不需主线程**,但与上面同处一次快照内,开销极小。
 * - 大集合(插件 / 世界 / 加载器链)统一经 [ServerStateSupport.bounded] 有界裁剪 + 计数,绝不产生大帧。
 * - 全部 `runCatching`兜底:任一子项异常 → 该项 N/A,不影响其余、不抛(沿用「探针只读优先、绝不成为事故源」)。
 */
object BukkitServerStateCollector {

    /**
     * 采集全量状态并编码为单行 JSON。整体绝不抛:任一分区异常降级为 `{ "error": ... }`,顶层始终产出合法 JSON。
     *
     * @return 全状态 JSON 字符串(server/worlds/jvm/classloader/scheduler/listeners)。
     */
    fun collectJson(folia: Boolean, regionStats: (String) -> WorldRegionStats?): String {
        val state = linkedMapOf<String, Any?>(
            "collectedAt" to System.currentTimeMillis(),
            "server" to section { serverSection() },
            "worlds" to section { worldsSection(folia, regionStats) },
            "jvm" to section { ServerStateSupport.jvmSnapshot() },
            "classloader" to section { classloaderSection() },
            "listeners" to section { listenersSection() },
        )
        // Folia 没有 Bukkit 的全局任务队列，不能把不适用的计数报告成 0。
        if (!folia) state["scheduler"] = section { schedulerSection() }
        return Json.encode(state)
    }

    /** 分区兜底:子项异常时该分区降级为 `{ "error": ... }`,不拖垮整帧。 */
    private inline fun section(block: () -> Any?): Any? =
        runCatching(block).getOrElse { linkedMapOf("error" to (it.message ?: "采集失败")) }

    /** server 分区:版本/视距/在线/MOTD/插件清单(有界)等。 */
    private fun serverSection(): Map<String, Any?> {
        val server = Bukkit.getServer()
        val plugins = Bukkit.getPluginManager().plugins.map { p ->
            linkedMapOf<String, Any?>(
                "name" to p.name,
                "version" to runCatching { p.description.version }.getOrDefault("?"),
                "enabled" to p.isEnabled,
            )
        }
        return linkedMapOf(
            "version" to server.version,
            "bukkitVersion" to server.bukkitVersion,
            "motd" to runCatching { server.motd }.getOrDefault(""),
            "viewDistance" to runCatching { server.viewDistance }.getOrDefault(-1),
            "onlinePlayers" to Bukkit.getOnlinePlayers().size,
            "maxPlayers" to server.maxPlayers,
            "onlineMode" to server.onlineMode,
            "whitelistEnabled" to runCatching { server.hasWhitelist() }.getOrDefault(false),
            "allowNether" to runCatching { server.allowNether }.getOrDefault(false),
            "allowEnd" to runCatching { server.allowEnd }.getOrDefault(false),
            "plugins" to ServerStateSupport.bounded(plugins),
        )
    }

    /** worlds 分区:每个世界 名/环境/区块/实体/方块实体/玩家数/难度(有界裁剪世界数)。 */
    private fun worldsSection(folia: Boolean, regionStats: (String) -> WorldRegionStats?): Map<String, Any?> =
        ServerStateSupport.bounded(Bukkit.getWorlds().map { worldEntry(it, folia, regionStats) })

    /** Folia 的未知计数显式写 null，只有普通 Bukkit 携带 seed。 */
    internal sealed interface WorldEntry {
        data class Folia(
            val name: String,
            val environment: String,
            val difficulty: String,
            val loadedChunks: Int?,
            val entities: Int?,
            val players: Int?,
            val tileEntities: Int? = null,
        ) : WorldEntry

        data class Bukkit(
            val name: String,
            val environment: String,
            val difficulty: String,
            val loadedChunks: Int,
            val entities: Int,
            val tileEntities: Int,
            val players: Int,
            val seed: Long,
        ) : WorldEntry
    }

    /** Folia 全局线程只读世界元数据和已有的 region 汇总，不遍历区块、实体或玩家，也不等待区域线程。 */
    internal fun worldEntry(w: World, folia: Boolean, regionStats: (String) -> WorldRegionStats?): WorldEntry {
        val name = w.name
        val environment = w.environment.name
        val difficulty = runCatching { w.difficulty.name }.getOrDefault("?")
        if (folia) {
            val stats = regionStats(name)
            return WorldEntry.Folia(
                name, environment, difficulty,
                loadedChunks = stats?.chunkCount,
                entities = stats?.entityCount,
                players = stats?.playerCount,
            )
        }
        val loadedChunks = runCatching { w.loadedChunks }.getOrNull()
        return WorldEntry.Bukkit(
            name, environment, difficulty,
            loadedChunks = loadedChunks?.size ?: -1,
            entities = runCatching { w.entities.size }.getOrDefault(-1),
            tileEntities = loadedChunks?.sumOf { runCatching { it.tileEntities.size }.getOrDefault(0) } ?: -1,
            players = runCatching { w.players.size }.getOrDefault(-1),
            seed = runCatching { w.seed }.getOrDefault(0L),
        )
    }

    /**
     * classloader 分区(重点):类加载计数 + 各插件类加载器层级链。
     *
     * 计数经 core [ServerStateSupport.classLoadingCounts](ClassLoadingMXBean,不枚举类);
     * 每个插件取其实例 `javaClass.classLoader`的 parent 链摘要(经 core 工具,只取加载器类名身份)。
     */
    private fun classloaderSection(): Map<String, Any?> {
        val perPlugin = Bukkit.getPluginManager().plugins.map { p ->
            val loader = runCatching { p.javaClass.classLoader }.getOrNull()
            linkedMapOf<String, Any?>(
                "plugin" to p.name,
                "loaderClass" to (runCatching { loader?.javaClass?.name }.getOrNull() ?: "?"),
                "chain" to ServerStateSupport.classLoaderChain(loader),
            )
        }
        return linkedMapOf(
            "counts" to ServerStateSupport.classLoadingCounts(),
            "pluginLoaders" to ServerStateSupport.bounded(perPlugin),
        )
    }

    /** scheduler 分区:待执行任务数 / 活跃 worker 数(版本通用 API)。 */
    private fun schedulerSection(): Map<String, Any?> {
        val scheduler = Bukkit.getScheduler()
        return linkedMapOf(
            "pendingTasks" to runCatching { scheduler.pendingTasks.size }.getOrDefault(-1),
            "activeWorkers" to runCatching { scheduler.activeWorkers.size }.getOrDefault(-1),
        )
    }

    /**
     * listeners 分区:已注册事件监听器条目数摘要(按插件经 [HandlerList.getRegisteredListeners] 逐插件统计)。
     *
     * 仅做计数级摘要(注册条目总数 + 按插件分组计数,有界),不逐条 dump 监听器实例(避免大数据)。
     * 按插件遍历([HandlerList.getRegisteredListeners] 的稳定单插件签名)而非全局 null 入参——
     * 后者在多数实现会 NPE;逐插件求和跨版本稳定,任一插件异常单独降级不影响整体。
     */
    private fun listenersSection(): Map<String, Any?> {
        val byPluginList = Bukkit.getPluginManager().plugins.mapNotNull { p ->
            val count = runCatching { HandlerList.getRegisteredListeners(p).size }.getOrNull() ?: return@mapNotNull null
            if (count == 0) null else linkedMapOf<String, Any?>("plugin" to p.name, "count" to count)
        }.sortedByDescending { it["count"] as Int }
        val total = byPluginList.sumOf { it["count"] as Int }
        return linkedMapOf(
            "totalRegistered" to total,
            "byPlugin" to ServerStateSupport.bounded(byPluginList),
        )
    }
}
