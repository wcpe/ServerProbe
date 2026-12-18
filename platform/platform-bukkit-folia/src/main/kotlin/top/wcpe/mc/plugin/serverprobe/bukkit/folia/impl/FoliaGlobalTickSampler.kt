package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.RegionizedServer
import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegionScheduler
import top.wcpe.mc.plugin.serverprobe.api.enums.TickSampleSource
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.TickSample
import top.wcpe.mc.plugin.serverprobe.api.sampler.ServerTickSampler
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

/**
 * Folia 全局 tick 采样器（source = [TickSampleSource.FOLIA_GLOBAL_REGION]）。
 *
 * ## 数据口径
 *
 * Folia 没有全局主线程，世界按 region 分区调度，**不存在整台服务器的 TPS**。唯一具有
 * 全局意义的时间片是 global region：时间流逝、天气、全局计划任务等非区域化工作都跑在
 * 它的 tick 上。Folia 为它维护与 region 完全同构的 5 个时间窗（5s/15s/1m/5m/15m）
 * `TickData`（`RegionizedServer.getGlobalTickData()` 返回的句柄与 region 的
 * `RegionScheduleHandle` 同型）——这正是官方 `/tps`（server health）命令的全局行口径。
 *
 * 因此本采样器把「全局 TPS/MSPT」语义定义为 **global region 的 tick 健康度**：
 * 它能回答「服务器 tick 基础设施是否在掉 tick」，但不包含任何 region 的计算负载
 * （逐 region 明细见 ObservedRegionMetrics），呈现层应据 source 区分语义。
 *
 * ## 降级模型
 *
 * 与 Paper/NMS 通路一致的一次性熔断：内部类型链接失败（服务端实现漂移）捕获一次
 * [LinkageError] 即永久熔断，此后直接返回全 null 样本，不再逐拍重试、不刷屏。
 * 运行期环境不变，状态只进不退。
 *
 * 除 [LinkageError] 外的异常**不在此处吞掉**：一律向上冒泡，由采集编排的统一兜底
 * （[top.wcpe.mc.plugin.serverprobe.core.orchestrator.MetricOrchestrator] 的 `runCatching`
 * + `ProbeLogger.error`）记录，避免 `Error`（OOM / StackOverflow）被静默吞成「全 null 样本」。
 *
 * 窗口内无 tick 数据时 `getTickReport*` 会返回 null（Folia `TickData.generateTickReport`
 * 在 `timeData.isEmpty() && inProgress == null` 时直接返回 null），这属正常瞬态——按
 * 「该窗口无值」处理，不视为链路故障、不触发熔断。
 */
class FoliaGlobalTickSampler : ServerTickSampler {

    override fun getSource(): TickSampleSource = TickSampleSource.FOLIA_GLOBAL_REGION

    /** 采样链路熔断标记：只进不退（false→true），运行期环境不变。 */
    @Volatile
    private var broken: Boolean = false

    override fun sample(): TickSample {
        if (broken) {
            return emptySample()
        }
        return try {
            sampleGlobalRegion()
        } catch (error: LinkageError) {
            // 一次性熔断：内部类型链接失败（服务端实现漂移）只告警一次，此后直接返回空样本。
            broken = true
            ProbeLogger.warn(
                "Folia global region tick 采样链路失败（全局 TPS/MSPT 降级 N/A）：${error.javaClass.simpleName}: ${error.message}"
            )
            emptySample()
        }
    }

    /** 读取 global region 三个窗口的 TickData 并组装采样结果。 */
    private fun sampleGlobalRegion(): TickSample {
        val handle: TickRegionScheduler.RegionScheduleHandle = RegionizedServer.getGlobalTickData()
        val nowNanos = System.nanoTime()
        // 窗口内无数据时返回 null（正常瞬态，如服务器刚启动）：按 null 传播给 tpsOf/msptOf 处理。
        val report1m: TickData.TickReportData? = handle.getTickReport1m(nowNanos)
        val report5m: TickData.TickReportData? = handle.getTickReport5m(nowNanos)
        val report15m: TickData.TickReportData? = handle.getTickReport15m(nowNanos)
        return TickSample.builder()
            .tps1m(tpsOf(report1m))
            .tps5m(tpsOf(report5m))
            .tps15m(tpsOf(report15m))
            .msptAvg(msptOf(report1m) { it.segmentAll() })
            .msptP95(msptOf(report1m) { it.segment5PercentWorst() })
            .msptP99(msptOf(report1m) { it.segment1PercentWorst() })
            .source(source)
            .build()
    }

    /** 全字段为 null 的样本（链路熔断后使用）；source 保持固有值。 */
    private fun emptySample(): TickSample = TickSample.builder()
        .tps1m(null)
        .tps5m(null)
        .tps15m(null)
        .msptAvg(null)
        .msptP95(null)
        .msptP99(null)
        .source(source)
        .build()

    private companion object {
        /** 纳秒/毫秒换算系数。 */
        const val NANOS_PER_MILLI = 1.0E6

        /** TPS 取全部分段均值；报告为 null（窗口内无数据）或均值非有限值时返回 null。 */
        fun tpsOf(report: TickData.TickReportData?): Double? =
            report?.tpsData()?.segmentAll()?.average()?.takeIf { it.isFinite() }

        /** MSPT（毫秒）取指定分段的均值；报告为 null 或均值非有限值时返回 null。 */
        inline fun msptOf(
            report: TickData.TickReportData?,
            segment: (TickData.SegmentedAverage) -> TickData.SegmentData,
        ): Double? = report?.let {
            (segment(it.timePerTickData()).average() / NANOS_PER_MILLI).takeIf { value -> value.isFinite() }
        }
    }
}
