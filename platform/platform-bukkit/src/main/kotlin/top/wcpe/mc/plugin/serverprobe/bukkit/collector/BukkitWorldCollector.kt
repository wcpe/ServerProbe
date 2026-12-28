package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Bukkit
import org.bukkit.World
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.WorldMetrics
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaObservedRegionService
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.WorldRegionStats
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.registry.ProbeRegistry
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import top.wcpe.mc.plugin.serverprobe.api.collector.WorldMetricsCollector as WorldMetricsCollectorApi

/**
 * Bukkit 世界指标采集器。
 *
 * 遍历所有世界,采集已加载区块数、实体数、方块实体(TileEntity)数及可选的按类型实体分布,
 * 聚合为各世界的 [WorldMetrics]。
 *
 * 普通 Bukkit 在主线程按 [ProbeConfig.worldSamplePeriodTicks] 限频采样，异步 [collect] 只读缓存。
 * Folia 的全局线程只缓存世界名，每次 [collect] 读取一轮最新区域汇总，避免失败或过期后继续上报旧值。
 * 缺汇总时区块和实体数均为 -1，方块实体数恒为 -1，按类型分布不可用。
 *
 * 仅在 Bukkit 平台生效([PlatformSide]);作为 IOC [Service] 由容器实例化并注入 [registry],
 * 初始化完成后自注册到 [ProbeRegistry] 供编排层发现。任务启停绑定本采集器生命周期
 * ([PostConstruct] 启动、[PreDestroy] 取消)。
 */
@Service
@PlatformSide(Platform.BUKKIT)
class BukkitWorldCollector : WorldMetricsCollectorApi {

    /** 组件注册中心,用于在初始化完成后自注册。 */
    @Inject
    lateinit var registry: ProbeRegistry

    /** Folia 已观测 region 服务;非 Folia 或降级时缺席(@Inject(required=false))。 */
    @Inject(required = false)
    lateinit var foliaObservedRegionService: FoliaObservedRegionService

    /** 每次采集只读取一轮 Folia 世界汇总，避免遍历途中跨轮或部分过期。 */
    internal var worldRegionStatsProvider: (() -> Map<String, WorldRegionStats>)? = null

    /** 采样线程只发布纯数据，异步采集不持有世界对象。 */
    private sealed interface WorldSample {
        class BukkitMetrics(val metrics: List<WorldMetrics>) : WorldSample
        class FoliaNames(val names: List<String>) : WorldSample
    }

    @Volatile
    private var cache: WorldSample = WorldSample.BukkitMetrics(emptyList())

    /** 主线程限频采样任务句柄;未启动或已停止时为 null。 */
    private var task: PlatformExecutor.PlatformTask? = null

    /**
     * 依赖注入完成后启动主线程限频采样任务并自注册。
     *
     * 采用 [PostConstruct] 而非构造期,确保 [registry] 已注入。采样任务以 `async = false`
     * 运行于主线程(读 Bukkit API 安全),单次采样异常被捕获记录,不中断调度。
     */
    @PostConstruct
    fun register() {
        // IOC 容器不感知 @PlatformSide,会在所有平台实例化本类;故在此显式平台门:
        // 仅 Bukkit 端注册,避免代理端触碰缺失的 Bukkit 类。
        if (Platform.CURRENT != Platform.BUKKIT) return
        // Folia 下把世界实体/区块统计接到已观测 region 服务的 RegionStats 汇总;
        // service 未注入(非 Folia 或降级)时保持 null,实体数回退 N/A。
        if (::foliaObservedRegionService.isInitialized) {
            worldRegionStatsProvider = foliaObservedRegionService::worldStatsSnapshot
        }
        task = submit(period = ProbeConfig.worldSamplePeriodTicks(), async = false) {
            runCatching { sampleWorlds() }.onFailure { ProbeLogger.error("世界采集失败", it) }
        }
        registry.register(this)
        ProbeLogger.info("世界采集器已注册,采样周期=${ProbeConfig.worldSamplePeriodTicks()} ticks")
    }

    /**
     * 卸载时取消采样任务,释放调度句柄。
     */
    @PreDestroy
    fun shutdown() {
        task?.cancel()
    }

    /** 每次读取只使用一份世界名单和一轮区域汇总。 */
    override fun collect(): List<WorldMetrics> = when (val sample = cache) {
        is WorldSample.BukkitMetrics -> sample.metrics
        is WorldSample.FoliaNames -> {
            val stats = worldRegionStatsProvider?.invoke().orEmpty()
            sample.names.map { name ->
                val regionStats = stats[name]
                WorldMetrics.builder()
                    .name(name)
                    .loadedChunks(regionStats?.chunkCount ?: N_A)
                    .entityCount(regionStats?.entityCount ?: N_A)
                    .tileEntityCount(N_A)
                    .entitiesByType(null)
                    .build()
            }
        }
    }

    /** 仅在普通主线程或 Folia 全局线程刷新。 */
    private fun sampleWorlds() {
        val folia = taboolib.platform.Folia.isFolia
        sampleWorlds(Bukkit.getWorlds(), folia, !folia && ProbeConfig.worldEntityTypes())
    }

    internal fun sampleWorlds(worlds: List<World>, folia: Boolean, withTypes: Boolean) {
        if (folia) {
            cache = WorldSample.FoliaNames(worlds.map { it.name })
            return
        }
        val metrics = worlds.map { world ->
            val loadedChunks = world.loadedChunks
            val entities = world.entities
            WorldMetrics.builder()
                .name(world.name)
                .loadedChunks(loadedChunks.size)
                .entityCount(entities.size)
                .tileEntityCount(loadedChunks.sumOf { it.tileEntities.size })
                .entitiesByType(if (withTypes) entities.groupingBy { it.type.name }.eachCount() else null)
                .build()
        }
        cache = WorldSample.BukkitMetrics(metrics)
    }

    private companion object {
        /** Folia 缺少对应统计时以 -1 表示不可用。 */
        private const val N_A = -1
    }
}
