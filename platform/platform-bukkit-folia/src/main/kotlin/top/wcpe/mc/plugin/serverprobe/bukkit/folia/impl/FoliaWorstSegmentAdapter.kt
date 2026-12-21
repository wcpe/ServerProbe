package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.TickData

/**
 * 归一化 Folia 的 worst 分段。
 *
 * 不同服务端版本的 [TickData.SegmentedAverage] 可能把 `segment5PercentWorst()` 与
 * `segment1PercentWorst()` 的数据放反；分段样本数才是稳定的语义依据：样本数较大的段是最差 5%，
 * 样本数较小的段是最差 1%。样本数相同时保留服务端访问器的原顺序，避免无证据重排。
 */
internal object FoliaWorstSegmentAdapter {

    /** 归一化后的最差 5% 与最差 1% 分段。 */
    data class WorstSegments(
        val worst5: TickData.SegmentData,
        val worst1: TickData.SegmentData,
    )

    /** 按分段样本数归位 worst5/worst1；相同计数时保持输入顺序。 */
    fun normalize(
        segment5PercentWorst: TickData.SegmentData,
        segment1PercentWorst: TickData.SegmentData,
    ): WorstSegments = if (segment5PercentWorst.count() >= segment1PercentWorst.count()) {
        WorstSegments(
            worst5 = segment5PercentWorst,
            worst1 = segment1PercentWorst,
        )
    } else {
        WorstSegments(
            worst5 = segment1PercentWorst,
            worst1 = segment5PercentWorst,
        )
    }
}
