package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Folia 内部 region 枚举与 TickData 读取的唯一反射边界。
 *
 * ## 为什么用枚举而不是事件手工组装
 * Folia 原生为每个 region 的 `RegionScheduleHandle` 维护 5 个时间窗（5s/15s/1m/5m/15m）的
 * `TickData`，其 `getTickReport*(currTimeNanos)` 返回权威的 per-region TPS/MSPT 分位与 utilisation
 * ——这正是 Folia 官方 `/tps`(server health) 命令的数据口径。相比在 tick 事件线程手工计时组装，
 * 该路径数据更准确（含 CPU time、真实分位段）、且不依赖事件线程上下文，规避了
 * 「`getCurrentRegion()` 仅在 tick 线程非空」「`@PostConstruct` 时机过早」一类脆弱点。
 *
 * ## 线程安全性（均经 Folia 源码核实）
 * - `ThreadedRegionizer.computeForAllRegions` 持 `regionLock.readLock()`，**任意线程安全**
 *   （官方 `CommandServerHealth` 即在命令线程枚举）；
 * - `RegionScheduleHandle.getTickReport*` 内部 `synchronized(this)`，线程安全；
 * - `RegionStats` 的三个计数器为 `AtomicInteger`（async-safe 只读，每 tick 由 region 线程刷新）；
 * - `region.getCenterChunk()` 每次对 owned chunks 排序，**非 O(1)**——调用方须按 region 缓存。
 *
 * 所有反射解析集中在 [create]；任一环失败返回 null 并记一次性 WARN（不静默吞、不伪造指标）。
 */
class FoliaRegionAccess private constructor(
    private val members: FoliaRegionMembers
) {

    /**
     * 单个 region 的一次性只读快照（在枚举回调内组装，跨线程仅传递此不可变数据）。
     *
     * @property internalId regionizer 的 region id（`region.id`，与官方日志/故障隔离口径一致）。
     * @property worldName bukkit 世界名。
     * @property centerChunkX/Z region 中心区块坐标（region 被 kill 后为 null）。
     * @property playerCount/entityCount/chunkCount 最近 tick 刷新的 region 统计。
     * @property handle 该 region 的调度句柄（供采集线程后续读 TickReport；其读取方法线程安全）。
     */
    data class RegionSnapshot(
        val internalId: Long,
        val worldName: String,
        val centerChunkX: Int?,
        val centerChunkZ: Int?,
        val playerCount: Int,
        val entityCount: Int,
        val chunkCount: Int,
        val handle: Any,
    )

    /** per-region tick 报告（已从 TickReportData 提取为纯数值，脱离反射类型）。 */
    data class TickReport(
        val collectedTicks: Int,
        val utilisation: Double,
        /** TPS：all/最差5%/最差1% 分段的均值（ticks/秒）。 */
        val tpsAvg: Double,
        val tpsWorst5: Double,
        val tpsWorst1: Double,
        /** MSPT：all/最差5%/最差1% 分段的均值（毫秒）。 */
        val msptAvg: Double,
        val msptWorst5: Double,
        val msptWorst1: Double,
    )

    /**
     * 枚举指定 bukkit 世界当前的全部 region，对每个执行 [consumer]。
     *
     * @param bukkitWorld `org.bukkit.World` 实例（经 `CraftWorld.getHandle()` 取 ServerLevel）。
     * @param consumer 对单个 region 的回调；在 readLock 内同步执行，不得做阻塞/重入 IO。
     */
    fun forEachRegion(bukkitWorld: Any, consumer: (RegionSnapshot) -> Unit) {
        // CraftWorld 在 Folia/Paper 1.20+ 位于版本化包(org.bukkit.craftbukkit.v1_20_R1)，
        // 类名随 MC 版本变化，不能硬编码——改为按实例运行时类解析 getHandle(并缓存)。
        val getHandle = resolveGetHandle(bukkitWorld) ?: return
        val serverLevel = getHandle.invoke(bukkitWorld) ?: return
        val regioniser = members.serverLevelRegioniser.get(serverLevel) ?: return
        members.computeForAllRegions.invoke(regioniser, java.util.function.Consumer<Any> { region ->
            runCatching { consumer(snapshotOf(region)) }
        })
    }

    /** 组装单个 region 的只读快照。centerChunk 由调用方缓存，此处直接读取当前值。 */
    private fun snapshotOf(region: Any): RegionSnapshot {
        val data = members.regionGetData.invoke(region)
        val stats = members.dataGetRegionStats.invoke(data)
        val center = members.regionGetCenterChunk.invoke(region)
        val world = members.dataWorld.get(data)
        val bukkitWorld = members.serverLevelGetWorld.invoke(world)
        return RegionSnapshot(
            internalId = members.regionId.getLong(region),
            worldName = members.worldGetName.invoke(bukkitWorld).toString(),
            centerChunkX = center?.let { members.chunkPosX.getInt(it) },
            centerChunkZ = center?.let { members.chunkPosZ.getInt(it) },
            playerCount = (members.statsGetPlayerCount.invoke(stats) as Number).toInt(),
            entityCount = (members.statsGetEntityCount.invoke(stats) as Number).toInt(),
            chunkCount = (members.statsGetChunkCount.invoke(stats) as Number).toInt(),
            handle = members.dataGetRegionSchedulingHandle.invoke(data),
        )
    }

    /**
     * 读取某 region 调度句柄的 1 分钟 tick 报告；region 尚无数据时返回 null。
     *
     * @param handle [RegionSnapshot.handle]（`RegionScheduleHandle`）。
     * @param currTimeNanos 当前纳秒（`System.nanoTime()`，与 Folia 内部时钟同源）。
     */
    fun tickReport1m(handle: Any, currTimeNanos: Long): TickReport? =
        extractReport(members.handleGetTickReport1m.invoke(handle, currTimeNanos))

    /** 读取 5 秒 tick 报告；region 尚无数据时返回 null。 */
    fun tickReport5s(handle: Any, currTimeNanos: Long): TickReport? =
        extractReport(members.handleGetTickReport5s.invoke(handle, currTimeNanos))

    /** 把 `TickData.TickReportData` 反射提取为纯数值 [TickReport]。 */
    private fun extractReport(report: Any?): TickReport? {
        if (report == null) {
            return null
        }
        val tps = members.reportTpsData.invoke(report)
        val mspt = members.reportTimePerTickData.invoke(report)
        return TickReport(
            collectedTicks = (members.reportCollectedTicks.invoke(report) as Number).toInt(),
            utilisation = (members.reportUtilisation.invoke(report) as Number).toDouble(),
            tpsAvg = segmentAvg(members.segmentedAll.invoke(tps)),
            tpsWorst5 = segmentAvg(members.segmented5Worst.invoke(tps)),
            tpsWorst1 = segmentAvg(members.segmented1Worst.invoke(tps)),
            // timePerTickData 单位为纳秒，换算为毫秒
            msptAvg = segmentAvg(members.segmentedAll.invoke(mspt)) / NANOS_PER_MILLI,
            msptWorst5 = segmentAvg(members.segmented5Worst.invoke(mspt)) / NANOS_PER_MILLI,
            msptWorst1 = segmentAvg(members.segmented1Worst.invoke(mspt)) / NANOS_PER_MILLI,
        )
    }

    private fun segmentAvg(segment: Any?): Double =
        (members.segmentAverage.invoke(segment) as Number).toDouble()

    /**
     * 按 bukkit 世界实例的运行时类解析 `getHandle`（CraftWorld 方法，返回 ServerLevel）。
     *
     * CraftWorld 包名随 MC 版本变化（v1_20_R1 等），故按实例类查找并缓存——同一服务器内所有世界
     * 共享同一 CraftWorld 类，缓存键用 Class 对象本身。解析失败记 null 并缓存负结果，避免每次反射。
     */
    private fun resolveGetHandle(bukkitWorld: Any): Method? {
        val clazz = bukkitWorld.javaClass
        return getHandleCache.computeIfAbsent(clazz) {
            runCatching { it.getMethod("getHandle") }.getOrNull() ?: UNRESOLVED
        }.takeUnless { it === UNRESOLVED }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1.0E6

        /** getHandle 解析缓存；UNRESOLVED 为负缓存占位（Method 不能为 null 值时的标记）。 */
        private val getHandleCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Method>()
        private val UNRESOLVED: Method = runCatching {
            FoliaRegionAccess::class.java.getDeclaredMethod("unresolvedPlaceholder")
        }.getOrElse { throw IllegalStateException("占位方法缺失") }

        @JvmStatic
        @Suppress("unused")
        private fun unresolvedPlaceholder() {
            // 仅作 UNRESOLVED 标记的载体，永不调用
        }

        /** 解析失败原因（供一次性 WARN 输出）；成功时为 null。 */
        @Volatile
        var lastCreateError: String? = null
            private set

        /**
         * 在 Folia 运行时解析全部必要反射成员；任一失败返回 null 并记录 [lastCreateError]。
         *
         * 不静默吞异常：调用方应据 [lastCreateError] 输出一次性中文 WARN。
         */
        fun create(): FoliaRegionAccess? {
            return runCatching {
                FoliaRegionAccess(resolveMembers())
            }.onFailure { error ->
                lastCreateError = "${error.javaClass.simpleName}: ${error.message}"
            }.getOrNull()
        }

        private fun resolveMembers(): FoliaRegionMembers {
            val serverLevel = Class.forName("net.minecraft.server.level.ServerLevel")
            val threadedRegion = Class.forName("io.papermc.paper.threadedregions.ThreadedRegionizer\$ThreadedRegion")
            val threadedRegionizer = Class.forName("io.papermc.paper.threadedregions.ThreadedRegionizer")
            val tickRegionData = Class.forName("io.papermc.paper.threadedregions.TickRegions\$TickRegionData")
            val regionStats = Class.forName("io.papermc.paper.threadedregions.TickRegions\$RegionStats")
            val regionScheduleHandle = Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler\$RegionScheduleHandle")
            val tickReportData = Class.forName("io.papermc.paper.threadedregions.TickData\$TickReportData")
            val segmentedAverage = Class.forName("io.papermc.paper.threadedregions.TickData\$SegmentedAverage")
            val segmentData = Class.forName("io.papermc.paper.threadedregions.TickData\$SegmentData")
            val chunkPos = Class.forName("net.minecraft.world.level.ChunkPos")
            val bukkitWorld = Class.forName("org.bukkit.World")

            // computeForAllRegions 参数为 java.util.function.Consumer
            val computeForAllRegions = threadedRegionizer.getMethod("computeForAllRegions", java.util.function.Consumer::class.java)

            return FoliaRegionMembers(
                serverLevelRegioniser = serverLevel.getField("regioniser"),
                serverLevelGetWorld = serverLevel.getMethod("getWorld"),
                computeForAllRegions = computeForAllRegions,
                regionId = threadedRegion.getField("id"),
                regionGetData = threadedRegion.getMethod("getData"),
                regionGetCenterChunk = threadedRegion.getMethod("getCenterChunk"),
                dataWorld = tickRegionData.getField("world"),
                dataGetRegionStats = tickRegionData.getMethod("getRegionStats"),
                dataGetRegionSchedulingHandle = tickRegionData.getMethod("getRegionSchedulingHandle"),
                statsGetPlayerCount = regionStats.getMethod("getPlayerCount"),
                statsGetEntityCount = regionStats.getMethod("getEntityCount"),
                statsGetChunkCount = regionStats.getMethod("getChunkCount"),
                worldGetName = bukkitWorld.getMethod("getName"),
                chunkPosX = chunkPos.getField("x"),
                chunkPosZ = chunkPos.getField("z"),
                handleGetTickReport1m = regionScheduleHandle.getMethod("getTickReport1m", Long::class.javaPrimitiveType),
                handleGetTickReport5s = regionScheduleHandle.getMethod("getTickReport5s", Long::class.javaPrimitiveType),
                reportCollectedTicks = tickReportData.getMethod("collectedTicks"),
                reportUtilisation = tickReportData.getMethod("utilisation"),
                reportTpsData = tickReportData.getMethod("tpsData"),
                reportTimePerTickData = tickReportData.getMethod("timePerTickData"),
                segmentedAll = segmentedAverage.getMethod("segmentAll"),
                segmented5Worst = segmentedAverage.getMethod("segment5PercentWorst"),
                segmented1Worst = segmentedAverage.getMethod("segment1PercentWorst"),
                segmentAverage = segmentData.getMethod("average"),
            )
        }
    }
}

/** Folia region 反射成员集合（不可变）。 */
private data class FoliaRegionMembers(
    val serverLevelRegioniser: Field,
    val serverLevelGetWorld: Method,
    val computeForAllRegions: Method,
    val regionId: Field,
    val regionGetData: Method,
    val regionGetCenterChunk: Method,
    val dataWorld: Field,
    val dataGetRegionStats: Method,
    val dataGetRegionSchedulingHandle: Method,
    val statsGetPlayerCount: Method,
    val statsGetEntityCount: Method,
    val statsGetChunkCount: Method,
    val worldGetName: Method,
    val chunkPosX: Field,
    val chunkPosZ: Field,
    val handleGetTickReport1m: Method,
    val handleGetTickReport5s: Method,
    val reportCollectedTicks: Method,
    val reportUtilisation: Method,
    val reportTpsData: Method,
    val reportTimePerTickData: Method,
    val segmentedAll: Method,
    val segmented5Worst: Method,
    val segmented1Worst: Method,
    val segmentAverage: Method,
)
