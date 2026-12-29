package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionWorldMetrics
import top.wcpe.mc.plugin.serverprobe.core.aggregator.Percentiles
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Folia region tick 观测的聚合缓冲（与平台解耦的纯逻辑，便于单元测试）。
 *
 * ## 数据源
 * 输入是来自 Folia 原生 `TickData` 的 per-region tick 报告（[RegionTickInput]，由独立子模块
 * `platform:platform-bukkit-folia` 的 [FoliaRegionReader] 实现**编译期直调**提取）。与旧的手工计时方案不同，TPS/MSPT 直接取 Folia 官方
 * 分位段均值，不再维护自建样本窗口——但保留 FR-12 的对外语义：
 * 只发布含在线玩家的「已观测 region」、region 消失后按保留期过期、合并/拆分产生新 `regionSequence`。
 *
 * ## 分位映射说明
 * `TickData` 不提供逐样本 p95/p99，而是按 best/worst 分组的段均值。此处将
 * `tpsP95/msptP95` 映射为最差 5% 段均值、`tpsP99/msptP99` 映射为最差 1% 段均值——
 * 它们刻画的是「最卡的那部分 tick 有多慢」，与分位数语义最接近且为官方口径。
 *
 * ## 过期模型
 * 过期判定完全收口在本类（`snapshot` 用 [retentionMillis] 比较 `nowMs - lastSeenMs`），
 * 单个 region 状态对象不持有任何过期逻辑。region 在本轮枚举中消失（merge/拆分/卸载）后，
 * 不再被 `offer` 刷新，`lastSeenMs` 停在上次，自然过期清理。
 *
 * ## 并发
 * `offer`/`retainAlive` 由枚举线程写、`snapshot` 由采集线程读，内部用 [ConcurrentHashMap]
 * + `@Volatile` 字段保证安全。
 */
class FoliaRegionTickBuffer internal constructor(private val retentionMillis: () -> Long) {

    @JvmOverloads
    constructor(expireAfterMs: Long = DEFAULT_EXPIRE_AFTER_MS) : this({ expireAfterMs }) {
        require(expireAfterMs > 0) { "region 过期时间必须为正数" }
    }

    private val nextSequence = AtomicLong()
    private val regions = ConcurrentHashMap<Long, ObservedRegion>()

    /**
     * 单个 region 的一次枚举输入（已从 Folia 内部类型提取为纯数据）。
     *
     * @property internalId regionizer 的 region id。
     * @property worldName bukkit 世界名。
     * @property centerChunkX/Z region 中心区块坐标；merge/split/destroy 瞬态可能暂时为 null。
     * @property playerCount 最近 tick 的在线玩家数。
     * @property entityCount 最近 tick 的实体总数（RegionStats 口径）。
     * @property chunkCount 最近 tick 的已加载区块总数（RegionStats 口径）。
     * @property tick1m 1 分钟 tick 报告；region 尚无数据时为 null。
     */
    data class RegionTickInput(
        val internalId: Long,
        val worldName: String,
        val centerChunkX: Int?,
        val centerChunkZ: Int?,
        val playerCount: Int,
        val entityCount: Int,
        val chunkCount: Int,
        val tick1m: TickValues?,
    )

    /** per-region tick 报告的纯数值（TPS/MSPT 分位段均值）。 */
    data class TickValues(
        val collectedTicks: Int,
        val utilisation: Double,
        val tpsAvg: Double,
        val tpsWorst5: Double,
        val tpsWorst1: Double,
        val msptAvg: Double,
        val msptWorst5: Double,
        val msptWorst1: Double,
    )

    /**
     * 登记一个 region 的当前观测。仅当 `playerCount > 0` 且能得到中心坐标时纳入「已观测 region」。
     *
     * 已有序列在 merge/split/destroy 瞬态读不到坐标时沿用上一次有效坐标并刷新观测；首次就没有
     * 坐标时仍不创建序列，避免伪造位置。region 是否已经从枚举中消失由 [retainAlive] 决定。
     *
     * @param input 当前 region 输入。
     * @param nowMs 当前 epoch 毫秒。
     */
    fun offer(input: RegionTickInput, nowMs: Long) {
        if (input.playerCount <= 0) {
            // 无玩家的 region 不作为「已观测 region」发布，已有状态保留并自然过期。
            return
        }
        regions.compute(input.internalId) { _, current ->
            val center = current?.centerFor(input)
                ?: if (input.centerChunkX != null && input.centerChunkZ != null) {
                    input.centerChunkX to input.centerChunkZ
                } else {
                    null
                }
            if (center == null) {
                // 首次观测没有完整坐标时不创建状态；后续由坐标恢复或 retainAlive 清理决定。
                return@compute current
            }
            if (current != null && current.sameSeries(center.first, center.second)) {
                current.refresh(input, nowMs)
                current
            } else {
                // 中心坐标变化（merge/split）或首次出现：建立新序列。
                ObservedRegion(
                    input.copy(centerChunkX = center.first, centerChunkZ = center.second),
                    nextSequence.incrementAndGet(),
                    nowMs,
                )
            }
        }
    }

    /**
     * 清理本轮枚举中已不存在的 region。
     *
     * 消失（merge/拆分/卸载）的 region 不再被刷新；本方法主动移除，避免依赖过期窗口拖延回收。
     * 仍存在的 region（无论是否有玩家）保留——有玩家的会被 `offer` 刷新，无玩家的自然过期。
     *
     * @param aliveIds 本轮枚举到的全部 region id。
     */
    fun retainAlive(aliveIds: Set<Long>) {
        regions.keys.removeIf { !aliveIds.contains(it) }
    }

    /** 返回尚未过期的已观测 region 明细及按世界加权汇总。 */
    fun snapshot(nowMs: Long): ObservedRegionSnapshot {
        // 全部区域使用同一份配置；热切换保留原有序列、计数和最后观测时间。
        val expireAfterMs = retentionMillis()
        val active = regions.values.mapNotNull { region ->
            if (nowMs - region.lastSeenMs > expireAfterMs) {
                regions.remove(region.internalId, region)
                null
            } else {
                region
            }
        }
        return ObservedRegionSnapshot(
            regions = active.map { it.metrics() }.sortedWith(REGION_ORDER),
            worlds = active.groupBy { it.worldName }.map(::worldSnapshot).sortedBy { it.worldName }
        )
    }

    private fun worldSnapshot(entry: Map.Entry<String, List<ObservedRegion>>): ObservedRegionWorldMetrics {
        val samples = entry.value
        val tpsValues = samples.mapNotNull { it.tick?.tpsAvg }.toDoubleArray()
        val msptValues = samples.mapNotNull { it.tick?.msptAvg }.toDoubleArray()
        return ObservedRegionWorldMetrics.builder()
            .worldName(entry.key)
            .activeRegions(samples.size)
            .playerCount(samples.sumOf { it.playerCount })
            .entityCount(samples.sumOf { it.entityCount })
            .chunkCount(samples.sumOf { it.chunkCount })
            .sampleCount(samples.sumOf { (it.tick?.collectedTicks ?: 0).toLong() })
            .tpsAvg(Percentiles.average(tpsValues))
            .tpsP95(Percentiles.percentile(tpsValues, P95))
            .tpsP99(Percentiles.percentile(tpsValues, P99))
            .msptAvg(Percentiles.average(msptValues))
            .msptP95(Percentiles.percentile(msptValues, P95))
            .msptP99(Percentiles.percentile(msptValues, P99))
            .build()
    }

    /** 已观测 region 的当前状态（不持有过期逻辑，过期判定由 buffer 收口）。 */
    private class ObservedRegion(
        input: RegionTickInput,
        private val sequence: Long,
        nowMs: Long,
    ) {
        val internalId = input.internalId
        val worldName = input.worldName
        private val centerChunkX = input.centerChunkX!!
        private val centerChunkZ = input.centerChunkZ!!

        @Volatile
        var playerCount = input.playerCount
            private set

        @Volatile
        var entityCount = input.entityCount
            private set

        @Volatile
        var chunkCount = input.chunkCount
            private set

        @Volatile
        var tick = input.tick1m
            private set

        @Volatile
        var lastSeenMs = nowMs
            private set

        /** 缺坐标时沿用缓存的完整中心；完整新坐标则交给调用方判定是否换序列。 */
        fun centerFor(input: RegionTickInput): Pair<Int, Int> =
            if (input.centerChunkX != null && input.centerChunkZ != null) {
                input.centerChunkX to input.centerChunkZ
            } else {
                centerChunkX to centerChunkZ
            }

        /** 中心坐标不变即同一序列（region id 相同前提下）。 */
        fun sameSeries(centerX: Int, centerZ: Int): Boolean =
            centerChunkX == centerX && centerChunkZ == centerZ

        fun refresh(input: RegionTickInput, nowMs: Long) {
            playerCount = input.playerCount
            entityCount = input.entityCount
            chunkCount = input.chunkCount
            tick = input.tick1m ?: tick
            lastSeenMs = nowMs
        }

        fun metrics(): ObservedRegionMetrics {
            val current = tick
            return ObservedRegionMetrics.builder()
                .worldName(worldName)
                .foliaRegionId(internalId)
                .regionSequence(sequence)
                .observed(true)
                .centerChunkX(centerChunkX)
                .centerChunkZ(centerChunkZ)
                .playerCount(playerCount)
                .entityCount(entityCount)
                .chunkCount(chunkCount)
                .sampleCount((current?.collectedTicks ?: 0).toLong())
                .tpsAvg(current?.tpsAvg)
                .tpsP95(current?.tpsWorst5)
                .tpsP99(current?.tpsWorst1)
                .msptAvg(current?.msptAvg)
                .msptP95(current?.msptWorst5)
                .msptP99(current?.msptWorst1)
                .lastSeenMs(lastSeenMs)
                .build()
        }
    }

    companion object {
        private const val DEFAULT_EXPIRE_AFTER_MS = 60_000L
        private const val P95 = 0.95
        private const val P99 = 0.99
        private val REGION_ORDER = compareBy<ObservedRegionMetrics> { it.worldName }
            .thenBy { it.centerChunkX }
            .thenBy { it.centerChunkZ }
            .thenBy { it.regionSequence }
    }
}
