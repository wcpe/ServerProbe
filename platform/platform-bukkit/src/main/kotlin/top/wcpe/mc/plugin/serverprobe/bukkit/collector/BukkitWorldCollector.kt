package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Bukkit
import org.bukkit.World
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.WorldMetrics
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaObservedRegionService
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
 * **线程模型**:读取 Bukkit 世界/区块/实体数据必须在服务器主线程,而编排层([MetricOrchestrator])
 * 在异步线程驱动采集。为此本采集器以 [ProbeConfig.worldSamplePeriodTicks] 为周期启动**主线程**
 * 限频采样任务([sampleWorlds]),把结果写入 [cache];[collect] 仅返回最近一次缓存(异步读 `@Volatile`
 * 字段安全)。世界采集开销高于轻量指标,独立限频避免每个 collect 周期重扫。
 *
 * **Folia 受限**：使用全部区域的 RegionStats 汇总区块和实体数，缺汇总时两项均为 -1。
 * 方块实体数恒为 -1，按类型分布不可用。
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

    /**
     * Folia 世界 region 统计的读取接缝。
     *
     * 生产路径下指向 [top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaObservedRegionService.worldRegionStats]
     * （实体/区块/玩家数按 region 汇总,官方 RegionStats 口径）;非 Folia 或服务降级时为 null,
     * 此时实体数回退为 N/A。开成可注入的函数接缝是为了让纯 JVM 单测能注入固定数据,
     * 而不必拉起 IOC 与 Folia 反射。
     */
    internal var worldRegionStatsProvider: ((String) -> top.wcpe.mc.plugin.serverprobe.bukkit.folia.WorldRegionStats?)? = null

    /**
     * 最近一次世界采样结果缓存。
     *
     * 由主线程采样任务写、由异步编排线程经 [collect] 读,故用 `@Volatile`保证可见性。
     */
    @Volatile
    private var cache: List<WorldMetrics> = emptyList()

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
            worldRegionStatsProvider = { name -> foliaObservedRegionService.worldRegionStats(name) }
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

    /**
     * 返回最近一次世界采样缓存。
     *
     * @return 各世界指标列表;尚无采样时为空列表。
     */
    override fun collect(): List<WorldMetrics> = cache

    /**
     * 遍历所有世界完成一次采样并刷新 [cache]。仅由调度器在主线程调用。
     *
     * 非 Folia:已加载区块数、实体总数(按开关附带类型分布)、方块实体数全量统计;
     * Folia：区块和实体数取区域汇总，方块实体数与类型分布不可用。
     */
    private fun sampleWorlds() = sampleWorlds(Bukkit.getWorlds(), taboolib.platform.Folia.isFolia, ProbeConfig.worldEntityTypes())

    internal fun sampleWorlds(worlds: List<World>, folia: Boolean, withTypes: Boolean) {
        cache = worlds.map { world ->
            if (folia) {
                val regionStats = worldRegionStatsProvider?.invoke(world.name)
                // 全局线程不读取区域私有的区块列表，也不等待区域任务。缺汇总仅本轮降级，真实零值照常发布。
                WorldMetrics.builder()
                    .name(world.name)
                    .loadedChunks(regionStats?.chunkCount ?: N_A)
                    .entityCount(regionStats?.entityCount ?: N_A)
                    .tileEntityCount(N_A)
                    .entitiesByType(null)
                    .build()
            } else {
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
        }
    }

    private companion object {
        /** Folia 缺少对应统计时以 -1 表示不可用。 */
        private const val N_A = -1
    }
}
