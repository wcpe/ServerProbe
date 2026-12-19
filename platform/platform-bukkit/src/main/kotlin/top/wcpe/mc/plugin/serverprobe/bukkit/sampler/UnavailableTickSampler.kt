package top.wcpe.mc.plugin.serverprobe.bukkit.sampler

import top.wcpe.mc.plugin.serverprobe.api.enums.TickSampleSource
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.TickSample
import top.wcpe.mc.plugin.serverprobe.api.sampler.ServerTickSampler

/**
 * 无全局 tick 数据采样器(source = [TickSampleSource.UNAVAILABLE])。
 *
 * 这是**降级兜底**实现:Folia 路径的全局 tick 采样器装配失败(实现类缺失或链接失败)时,
 * 由 [TickSamplerFactory] 选用。正常情况下 Folia 的全局 TPS/MSPT 走
 * [TickSampleSource.FOLIA_GLOBAL_REGION](global region 原生 TickData 口径),
 * 本实现只在降级链路上出现,[sample] 返回六个数值字段全为 null 的 [TickSample],
 * 由呈现层据 source 标注 N/A。
 */
class UnavailableTickSampler : ServerTickSampler {

    override fun getSource(): TickSampleSource = TickSampleSource.UNAVAILABLE

    /**
     * 返回全 N/A 的采样结果。
     *
     * @return 六个数值字段均为 null 的 [TickSample]。
     */
    override fun sample(): TickSample = TickSample.builder()
        .tps1m(null)
        .tps5m(null)
        .tps15m(null)
        .msptAvg(null)
        .msptP95(null)
        .msptP99(null)
        .source(source)
        .build()
}
