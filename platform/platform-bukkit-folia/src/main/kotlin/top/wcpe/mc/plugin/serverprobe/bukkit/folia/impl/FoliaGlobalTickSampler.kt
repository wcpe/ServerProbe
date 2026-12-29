package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.RegionizedServer
import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegionScheduler
import top.wcpe.mc.plugin.serverprobe.api.enums.TickSampleSource
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.TickSample
import top.wcpe.mc.plugin.serverprobe.api.sampler.ServerTickSampler
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.util.concurrent.atomic.AtomicBoolean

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
class FoliaGlobalTickSampler(
    /** 测试时注入读取函数；生产默认读取 Folia global region。 */
    sampleProvider: (() -> TickSample)? = null,
) : ServerTickSampler {

    override fun getSource(): TickSampleSource = TickSampleSource.FOLIA_GLOBAL_REGION

    private val circuit = FoliaGlobalTickCircuit(
        read = sampleProvider ?: ::sampleGlobalRegion,
        empty = ::emptySample,
        onLinkageError = { error ->
            ProbeLogger.warn(
                "Folia global region tick 采样链路失败（全局 TPS/MSPT 降级 N/A）：${error.javaClass.simpleName}: ${error.message}"
            )
        },
    )

    override fun sample(): TickSample = circuit.sample()

    /**
     * 读取 global region 三个窗口的 TickData 并组装采样结果。
     *
     * 每次采样都重新取得 handle，不缓存可能随服务端生命周期替换的句柄；锁内复制窗口，锁外排序。
     */
    private fun sampleGlobalRegion(): TickSample {
        val handle: TickRegionScheduler.RegionScheduleHandle = RegionizedServer.getGlobalTickData()
        val nowNanos = System.nanoTime()
        // 窗口内无数据时返回 null（正常瞬态，如服务器刚启动）：按 null 传播给 tpsOf/msptOf 处理。
        val report1m: TickData.TickReportData? = FoliaTickReports.report(handle, FoliaTickReports.Window.ONE, nowNanos)
        val report5m: TickData.TickReportData? = FoliaTickReports.report(handle, FoliaTickReports.Window.FIVE, nowNanos)
        val report15m: TickData.TickReportData? = FoliaTickReports.report(handle, FoliaTickReports.Window.FIFTEEN, nowNanos)
        val worstSegments = report1m?.timePerTickData()?.let { data ->
            FoliaWorstSegmentAdapter.normalize(
                data.segment5PercentWorst(),
                data.segment1PercentWorst(),
            )
        }
        return TickSample.builder()
            .tps1m(tpsOf(report1m))
            .tps5m(tpsOf(report5m))
            .tps15m(tpsOf(report15m))
            .msptAvg(msptOf(report1m) { it.segmentAll() })
            .msptP95(msptOf(worstSegments?.worst5))
            .msptP99(msptOf(worstSegments?.worst1))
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
        /** TPS 取全部分段均值；报告为 null 或均值非有限值时返回 null。 */
        fun tpsOf(report: TickData.TickReportData?): Double? =
            FoliaGlobalTickSampleMath.finiteOrNull(report?.tpsData()?.segmentAll()?.average())

        /** MSPT（毫秒）取指定分段的均值；报告为 null 或均值非有限值时返回 null。 */
        inline fun msptOf(
            report: TickData.TickReportData?,
            segment: (TickData.SegmentedAverage) -> TickData.SegmentData,
        ): Double? = report?.let {
            msptOf(segment(it.timePerTickData()))
        }

        /** MSPT（毫秒）取已归位分段的均值；分段为空或均值非有限值时返回 null。 */
        fun msptOf(segment: TickData.SegmentData?): Double? =
            FoliaGlobalTickSampleMath.msptMillisOrNull(segment?.average())
    }
}

/** 全局 tick 采样的有限值转换，独立于 Folia 类型以便无服务端类测试。 */
internal object FoliaGlobalTickSampleMath {
    /** 纳秒/毫秒换算系数。 */
    private const val NANOS_PER_MILLI = 1.0E6

    /** 空值或非有限值不进入对外指标。 */
    fun finiteOrNull(value: Double?): Double? = value?.takeIf { it.isFinite() }

    /** 将纳秒均值换算为毫秒，并过滤空值与非有限值。 */
    fun msptMillisOrNull(nanos: Double?): Double? =
        finiteOrNull(nanos?.div(NANOS_PER_MILLI))
}

/**
 * 全局 tick 读取的 LinkageError 熔断器。
 *
 * 不引入阻塞锁：允许已经在途的读取继续完成，仅用 CAS 保证链路错误回调只执行一次。
 */
internal class FoliaGlobalTickCircuit<T>(
    private val read: () -> T,
    private val empty: () -> T,
    private val onLinkageError: (LinkageError) -> Unit,
) {
    private val broken = AtomicBoolean(false)

    /** 读取一次；链路错误后永久返回空样本。 */
    fun sample(): T {
        if (broken.get()) return empty()
        return try {
            read()
        } catch (error: LinkageError) {
            if (broken.compareAndSet(false, true)) {
                onLinkageError(error)
            }
            empty()
        }
    }
}
