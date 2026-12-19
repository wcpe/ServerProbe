package top.wcpe.mc.plugin.serverprobe.api.enums;

/**
 * TPS/MSPT 采样来源。
 *
 * 标识一份 tick 采样数据是通过哪种途径获取的,用于呈现层说明数据可信度与兼容性背景
 * (TPS/MSPT 是唯一需要多版本/多平台兼容处理的关键指标)。
 *
 * - {@link #PAPER_API}:经 Paper 提供的官方 API 获取(如 {@code getTPS()})。
 * - {@link #NMS_RECENT_TPS}:经 NMS 反射读取服务端内部最近 TPS(无 Paper API 的版本/纯 CraftBukkit 兜底)。
 * - {@link #SELF_SAMPLING}:由探针自建 tick 采样器统计得出。
 * - {@link #FOLIA_GLOBAL_REGION}:Folia 的 global region tick 健康度(原生 TickData 口径)。
 * - {@link #UNAVAILABLE}:无法采集全局值(采样实现装配失败的兜底;此时各 TPS/MSPT 字段为 N/A)。
 */
public enum TickSampleSource {
    /** 经 Paper 官方 API 获取。 */
    PAPER_API,

    /** 经 NMS 反射读取服务端内部最近 TPS。 */
    NMS_RECENT_TPS,

    /** 由探针自建 tick 采样器统计得出。 */
    SELF_SAMPLING,

    /** 无法采集全局值(采样实现装配失败的兜底,全局标 N/A)。 */
    UNAVAILABLE,

    /**
     * Folia 的 global region tick 健康度。
     *
     * Folia 没有全局主线程,tick 按 region 调度,因此不存在「整台服务器的 TPS」。
     * 唯一具有全局意义的时间片是 global region(负责时间/天气等非区域化工作),
     * 其 1m/5m/15m 窗口的 TPS/MSPT 由原生 TickData(与官方 /tps 命令同口径)给出,
     * 可作为服务器 tick 健康度的全局近似。注意它不含各 region 的计算负载,
     * 逐 region 明细见 ObservedRegionMetrics。
     */
    FOLIA_GLOBAL_REGION
}
