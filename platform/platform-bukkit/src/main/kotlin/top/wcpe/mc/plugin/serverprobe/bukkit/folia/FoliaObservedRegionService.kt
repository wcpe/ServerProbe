package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import org.bukkit.Bukkit
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.platform.Folia
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Folia 已观测 region 的采集入口（枚举 + 原生 TickData 方案）。
 *
 * ## 为什么改方案
 * 旧实现监听 `ServerTickStart/EndEvent` 在 tick 线程手工计时组装 MSPT/TPS，实测在 Folia 1.20.1
 * 全程读数为 0/-1。根因是该路径过度依赖脆弱的线程上下文（`getCurrentRegion()` 仅在 tick 线程
 * 非空）与静默吞异常，且放弃了 Folia 原生更权威的数据源。本实现改为：
 *
 * 1. **枚举**：经 `ThreadedRegionizer.computeForAllRegions`（readLock 保护，任意线程安全，
 *    与官方 `/tps` 命令同口径）枚举所有世界的全部 region；
 * 2. **权威数据**：直接读 `RegionScheduleHandle.getTickReport1m/5s` 的 `TickData`（per-region
 *    TPS/MSPT 分位段 + utilisation，Folia 官方 server health 口径），不再手工计时；
 * 3. **实体/玩家/区块数**：读 `RegionStats`（async-safe，每 tick 刷新），同时按世界汇总供
 *    世界采集器替代硬编码的 -1。
 *
 * ## 线程模型
 * 枚举由独立守护线程周期执行（`computeForAllRegions`/`getTickReport*`/`RegionStats` 均线程安全，
 * 无需占用任何 region 线程或主线程）。聚合结果写入 [FoliaRegionTickBuffer]，
 * 采集线程经 [snapshot] 读取 `@Volatile` 缓存。
 *
 * ## 降级
 * 读取器装配失败（内部类型链接漂移等）时输出一次性中文 WARN（含具体原因），
 * 跳过 region 指标但**不影响其余采集**。实现位于 `platform-bukkit-folia` 模块：
 * 仅编译期绑定 `io.papermc.paper.threadedregions` 补丁类型（跨映射同名），少数必须
 * 经过 `net.minecraft` 的接触点由运行时映射无关桥接解析，同一份字节码兼容任意映射。
 */
@Service
@PlatformSide(Platform.BUKKIT)
class FoliaObservedRegionService {

    private lateinit var buffer: FoliaRegionTickBuffer
    private var samplerThread: Thread? = null
    private val stopped = AtomicBoolean(false)

    /** region 读取器；由独立子模块提供实现，非 Folia 或装配失败时为 null。 */
    private var reader: FoliaRegionReader? = null

    /** 采样时间与各世界的计数作为一个整体发布，读者只会看到完整的一轮。 */
    private data class WorldStatsSample(val startedAtNanos: Long, val byWorld: Map<String, WorldRegionStats>)

    @Volatile
    private var worldStats: WorldStatsSample? = null

    /** 与原生 tick 报告共用单调时钟，避免系统校时影响采样时效。 */
    internal var nanoTime: () -> Long = System::nanoTime

    /** 启动周期枚举采样（仅 Folia）。 */
    @PostConstruct
    fun start() {
        if (Platform.CURRENT != Platform.BUKKIT) {
            return
        }
        if (!Folia.isFolia) {
            return
        }
        buffer = FoliaRegionTickBuffer(
            expireAfterMs = ProbeConfig.foliaObservedRegionExpireSeconds() * MILLIS_PER_SECOND
        )
        // 装配读取器：实现类在独立子模块（Java 17 编译，只在 Folia 上加载）。
        // 装配失败不阻断——region 指标是增强信息，取不到不影响探针本体。
        val loaded = FoliaRegionReaderLoader.load()
        if (loaded == null) {
            ProbeLogger.warn(
                "Folia region 读取器不可用（已跳过 region 指标）：${FoliaRegionReaderLoader.lastLoadError ?: "未知原因"}"
            )
            return
        }
        reader = loaded
        stopped.set(false)
        val thread = Thread({ sampleLoop() }, "ServerProbe-FoliaRegionSampler")
        thread.isDaemon = true
        samplerThread = thread
        thread.start()
        ProbeLogger.info("已启用 Folia 已观测 region 采集（原生 TickData 口径，周期=${SAMPLE_PERIOD_MS}ms）")
    }

    /** 停止周期采样线程。 */
    @PreDestroy
    fun stop() {
        stopped.set(true)
        worldStats = null
        samplerThread?.interrupt()
        samplerThread = null
    }

    /** 返回当前保留窗口中的 region 明细与世界汇总。 */
    fun snapshot(): ObservedRegionSnapshot = if (::buffer.isInitialized) {
        buffer.snapshot(System.currentTimeMillis())
    } else {
        ObservedRegionSnapshot(emptyList(), emptyList())
    }

    /** 每次查询只取一轮实时计数。采样线程卡住时也要过期，不沿用历史曲线的保留窗口。 */
    internal fun worldStatsSnapshot(): Map<String, WorldRegionStats> {
        val sample = worldStats ?: return emptyMap()
        if (stopped.get() || nanoTime() - sample.startedAtNanos >= WORLD_STATS_MAX_AGE_NANOS) return emptyMap()
        return sample.byWorld
    }

    /** 返回指定世界的实时汇总。无数据或已过期时为 null。 */
    fun worldRegionStats(worldName: String): WorldRegionStats? = worldStatsSnapshot()[worldName]

    /** 周期采样循环：枚举所有世界 region → 喂入 buffer + 汇总世界统计。 */
    private fun sampleLoop() {
        while (!stopped.get() && sampleOnce()) {
            try {
                Thread.sleep(SAMPLE_PERIOD_MS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /** 失败立即撤下旧计数。普通错误下轮重试，链接错误熔断退出。 */
    private fun sampleOnce(): Boolean {
        val error = runCatching { worldStats = collectWorldStats() }.exceptionOrNull() ?: return true
        worldStats = null
        if (error is LinkageError) {
            ProbeLogger.warn(
                "Folia region 采样链路失败（region 指标降级 N/A，不再重试）：${error.javaClass.simpleName}: ${error.message}"
            )
            return false
        }
        ProbeLogger.warn("Folia region 采样失败（已降级继续）：${error.javaClass.simpleName}: ${error.message}")
        return true
    }

    /** 从枚举开始计时，耗时过长的采样即使最终完成也不能看作新数据。 */
    private fun collectWorldStats(): WorldStatsSample? {
        val access = reader ?: return null
        val nowMs = System.currentTimeMillis()
        val nowNanos = nanoTime()
        val aliveIds = HashSet<Long>()
        val worldAggregate = HashMap<String, StatsAccumulator>()

        for (world in Bukkit.getWorlds()) {
            val active = ArrayList<FoliaRegionReader.RegionSnapshot>()
            access.forEachRegion(world) { region ->
                // 无人区域也计入存活和世界总数；完全没有区域时不创建虚假的零值汇总。
                aliveIds.add(region.internalId)
                worldAggregate.getOrPut(region.worldName) { StatsAccumulator() }
                    .add(region.entityCount, region.chunkCount, region.playerCount)
                if (region.playerCount > 0) active.add(region)
            }
            // 原生报告有独立的同步机制，退出区域读锁后再生成，句柄仅在本轮使用。
            for (region in active) {
                val report = access.tickReport1m(region.handle, nowNanos)
                buffer.offer(
                    FoliaRegionTickBuffer.RegionTickInput(
                        internalId = region.internalId,
                        worldName = region.worldName,
                        centerChunkX = region.centerChunkX,
                        centerChunkZ = region.centerChunkZ,
                        playerCount = region.playerCount,
                        entityCount = region.entityCount,
                        chunkCount = region.chunkCount,
                        tick1m = report?.let {
                            FoliaRegionTickBuffer.TickValues(
                                collectedTicks = it.collectedTicks,
                                utilisation = it.utilisation,
                                tpsAvg = it.tpsAvg,
                                tpsWorst5 = it.tpsWorst5,
                                tpsWorst1 = it.tpsWorst1,
                                msptAvg = it.msptAvg,
                                msptWorst5 = it.msptWorst5,
                                msptWorst1 = it.msptWorst1,
                            )
                        },
                    ),
                    nowMs,
                )
            }
        }

        buffer.retainAlive(aliveIds)
        return WorldStatsSample(nowNanos, Collections.unmodifiableMap(worldAggregate.mapValues { it.value.toStats() }))
    }

    /** 世界实体/区块/玩家汇总的累加器。 */
    private class StatsAccumulator {
        private var entities = 0
        private var chunks = 0
        private var players = 0

        fun add(entityCount: Int, chunkCount: Int, playerCount: Int) {
            entities += entityCount
            chunks += chunkCount
            players += playerCount
        }

        fun toStats(): WorldRegionStats = WorldRegionStats(entities, chunks, players)
    }

    private companion object {
        private const val MILLIS_PER_SECOND = 1_000L

        /** 枚举采样周期（毫秒）。region 统计每 tick 刷新，1s 周期足够捕捉变化且开销可控。 */
        private const val SAMPLE_PERIOD_MS = 1_000L

        /** 容忍短暂调度抖动，满三个采样周期未刷新即视为缺测。 */
        private val WORLD_STATS_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(3 * SAMPLE_PERIOD_MS)
    }
}

/**
 * 单个世界的 region 汇总统计（实体/区块/玩家）。
 *
 * @property entityCount 该世界全部 region 的实体总数。
 * @property chunkCount 该世界全部 region 的已加载区块总数。
 * @property playerCount 该世界全部 region 的玩家总数。
 */
data class WorldRegionStats(
    val entityCount: Int,
    val chunkCount: Int,
    val playerCount: Int,
)

/**
 * 已观测 region 的聚合快照（明细 + 按世界加权汇总）。
 *
 * 由 [FoliaObservedRegionService.snapshot] 返回，供服务器采集器与世界明细提供者复用。
 *
 * @property regions 未过期的已观测 region 明细。
 * @property worlds 按世界汇总的加权指标。
 */
data class ObservedRegionSnapshot(
    val regions: List<top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionMetrics>,
    val worlds: List<top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionWorldMetrics>,
)
