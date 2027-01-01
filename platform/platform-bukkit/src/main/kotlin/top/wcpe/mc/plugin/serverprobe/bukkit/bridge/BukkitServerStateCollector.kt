package top.wcpe.mc.plugin.serverprobe.bukkit.bridge

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.event.HandlerList
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.RegisteredListener
import top.wcpe.mc.plugin.serverprobe.bukkit.collector.TileEntityCounter
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.WorldRegionStats
import top.wcpe.mc.plugin.serverprobe.core.bridge.ServerStateSupport
import top.wcpe.mc.plugin.serverprobe.core.json.Json
import java.util.IdentityHashMap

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
 * [capture] 在 Bukkit 主线程或 Folia 全局线程读取平台数据。
 * [collectJson] 在桥工作线程组装 JVM、加载器链、监听器排名并编码，各分区独立降级。
 */
object BukkitServerStateCollector {

    /** 只保留一轮查询所需的数据，不能把玩家、世界、插件或监听器传到桥线程。 */
    class Snapshot internal constructor(
        internal val state: Map<String, Any?>,
        internal val loaders: Result<List<Pair<String, ClassLoader?>>>,
        internal val listeners: Result<List<ListenerCount>>,
    )

    internal data class ListenerCount(val plugin: String, val count: Int)

    fun capture(folia: Boolean, regionStats: (String) -> WorldRegionStats?): Snapshot {
        val plugins = runCatching { Bukkit.getPluginManager().plugins }
        val state = linkedMapOf<String, Any?>(
            "collectedAt" to System.currentTimeMillis(),
            "server" to section { serverSection(plugins.getOrThrow()) },
            "worlds" to section { worldsSection(folia, regionStats) },
        )
        // Folia 没有 Bukkit 的全局任务队列，不能把不适用的计数报告成 0。
        if (!folia) state["scheduler"] = section { schedulerSection() }
        return Snapshot(
            state,
            plugins.mapCatching { all -> all.map { it.name to runCatching { it.javaClass.classLoader }.getOrNull() } },
            plugins.mapCatching { all ->
                countListeners(all, HandlerList.getHandlerLists().asSequence().map { it.registeredListeners })
            },
        )
    }

    /** 桥工作线程读取 JVM 数据并编码，不再访问任何 Bukkit 实例。 */
    fun collectJson(snapshot: Snapshot): String {
        val state = LinkedHashMap(snapshot.state)
        state["jvm"] = section { ServerStateSupport.jvmSnapshot() }
        state["classloader"] = section { classloaderSection(snapshot.loaders.getOrThrow()) }
        state["listeners"] = section { listenersSection(snapshot.listeners.getOrThrow()) }
        return Json.encode(state)
    }

    /** 分区兜底:子项异常时该分区降级为 `{ "error": ... }`,不拖垮整帧。 */
    private inline fun section(block: () -> Any?): Any? =
        runCatching(block).getOrElse { linkedMapOf("error" to (it.message ?: "采集失败")) }

    /** server 分区:版本/视距/在线/MOTD/插件清单(有界)等。 */
    private fun serverSection(all: Array<out Plugin>): Map<String, Any?> {
        val server = Bukkit.getServer()
        val plugins = all.map { p ->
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
            tileEntities = loadedChunks?.let { TileEntityCounter().countAvailable(it) } ?: -1,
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
    private fun classloaderSection(loaders: List<Pair<String, ClassLoader?>>): Map<String, Any?> {
        val perPlugin = loaders.map { (name, loader) ->
            linkedMapOf<String, Any?>(
                "plugin" to name,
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

    /** 每个事件列表只取一次，以插件实例归并，避免按插件反复扫描全部注册项。 */
    internal fun countListeners(
        plugins: Array<out Plugin>,
        lists: Sequence<Array<out RegisteredListener>>,
    ): List<ListenerCount> {
        val counts = IdentityHashMap<Plugin, Int>()
        for (list in lists) {
            for (listener in list) {
                val plugin = listener.plugin
                counts[plugin] = (counts[plugin] ?: 0) + 1
            }
        }
        // 保持原插件顺序，排除已卸载插件的残余注册项。
        return plugins.mapNotNull { plugin -> counts[plugin]?.let { ListenerCount(plugin.name, it) } }
    }

    private fun listenersSection(counts: List<ListenerCount>): Map<String, Any?> = linkedMapOf(
        "totalRegistered" to counts.sumOf { it.count },
        "byPlugin" to ServerStateSupport.bounded(counts.sortedByDescending { it.count }),
    )
}
