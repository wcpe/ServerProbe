package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Bukkit
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.WorldMetrics
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaObservedRegionService
import top.wcpe.mc.plugin.serverprobe.bukkit.thread.PlatformThreadBridge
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
 * **Folia 受限**:Folia 下实体/方块实体按区域分线程管理,需逐区块 `callRegion`才能安全统计,
 * 成本较高(M2 后续完整支持)。当前 Folia 路线仅给出已加载区块数,实体/方块实体数置 -1(N/A)、
 * 按类型分布置 null。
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
     * Folia:仅已加载区块数,实体/方块实体数置 -1(N/A)、类型分布置 null(详见类 KDoc)。
     */
    private fun sampleWorlds() {
        // Folia 下实体/方块实体逐区块统计成本高;实体/玩家/区块数改由
        // FoliaObservedRegionService 的 RegionStats 按 region 汇总(async-safe,官方口径),
        // 方块实体与类型分布在 Folia 下无公开来源,仍为 N/A。
        val folia = taboolib.platform.Folia.isFolia
        val withTypes = ProbeConfig.worldEntityTypes()
        cache = Bukkit.getWorlds().map { world ->
            if (folia) {
                val regionStats = worldRegionStatsProvider?.invoke(world.name)
                // Folia:loadedChunks 是 region 私有状态,必须在该世界自己的 region 线程上读。
                // 采样任务本身跑在 global region 线程,直接读会抛 IllegalStateException。
                // 阻塞回退仅在 RegionStats 缺数据时启用——RegionStats 可用时每周期每世界
                // 仍阻塞 region 线程最长 4s 是实锤浪费（高负载服务器上几乎必然超时刷警告）。
                // 无玩家世界的 region 不 tick——阻塞回退在那里等的是永不执行的任务，
                // 4s 超时是数学必然（nether/end 是典型）。超时后退避 10 个周期再试：
                // 持续超时的世界每周期刷警告+空等纯属放大器，偶尔恢复的世界仍能重新拿到读数。
                val backoffUntil = chunkFallbackBackoff[world.name] ?: 0L
                val chunkCount = if (regionStats?.chunkCount != null || System.currentTimeMillis() < backoffUntil) {
                    null
                } else {
                    runCatching {
                        PlatformThreadBridge.callRegion(world, "世界采样-区块数") { world.loadedChunks.size }
                    }.onFailure { error ->
                        chunkFallbackBackoff[world.name] = System.currentTimeMillis() + CHUNK_FALLBACK_BACKOFF_MS
                        ProbeLogger.warn(
                            "世界 ${world.name} 区块数读取失败（已跳过，退避 ${CHUNK_FALLBACK_BACKOFF_MS / 1000}s）：" +
                                "${error.javaClass.simpleName}: ${error.message}",
                        )
                    }.getOrNull()
                }
                WorldMetrics.builder()
                    .name(world.name)
                    // 区块数优先采用 RegionStats 汇总(逐 region 权威计数);无数据时回退已加载区块列表长度
                    .loadedChunks(regionStats?.chunkCount ?: chunkCount ?: N_A)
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

    /** 区块数阻塞回退的逐世界退避表（世界名 → 退避截止毫秒）；仅采样线程读写。 */
    private val chunkFallbackBackoff = HashMap<String, Long>()

    private companion object {

        /** 不可用占位:Folia 受限时实体/方块实体数以 -1 表示 N/A。 */
        private const val N_A = -1

        /** 阻塞回退超时后的退避时长（毫秒）：采样周期 30s，10 个周期即 5 分钟。 */
        private const val CHUNK_FALLBACK_BACKOFF_MS = 300_000L
    }
}
