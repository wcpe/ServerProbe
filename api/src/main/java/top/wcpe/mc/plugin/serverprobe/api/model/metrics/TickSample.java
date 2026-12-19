package top.wcpe.mc.plugin.serverprobe.api.model.metrics;

import top.wcpe.mc.plugin.serverprobe.api.enums.TickSampleSource;

/**
 * 服务器 tick 采样数据(TPS/MSPT)。
 *
 * TPS 为每秒 tick 数(理想 20),MSPT 为单 tick 耗时(毫秒,{@code >50ms} 即掉 tick)。
 * 所有数值字段均可空:**为 null 表示该项 N/A**(采样实现装配失败等不可用情形),
 * 具体不可用原因可结合 source 判断。
 *
 * Folia 下本对象表示 global region(时间/天气等非区域化工作所在的时间片)的 tick
 * 健康度,source 为 {@code FOLIA_GLOBAL_REGION};逐 region 明细见 ObservedRegionMetrics。
 */
@lombok.Value
@lombok.Builder(toBuilder = true)
public final class TickSample {
    /** 最近 1 分钟平均 TPS;N/A 时为 null。 */
    Double tps1m;
    /** 最近 5 分钟平均 TPS;N/A 时为 null。 */
    Double tps5m;
    /** 最近 15 分钟平均 TPS;N/A 时为 null。 */
    Double tps15m;
    /** MSPT 平均值(毫秒);N/A 时为 null。 */
    Double msptAvg;
    /** MSPT p95 分位(毫秒);N/A 时为 null。 */
    Double msptP95;
    /** MSPT p99 分位(毫秒);N/A 时为 null。 */
    Double msptP99;
    /** 本次采样的数据来源。 */
    TickSampleSource source;
}
