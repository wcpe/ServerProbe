package top.wcpe.mc.plugin.serverprobe.core.buffer

import top.wcpe.mc.plugin.serverprobe.api.model.metrics.MetricSnapshot
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.taboolib.ioc.annotation.Service

/**
 * 指标快照近期历史缓冲(近期历史数据源)。
 *
 * 在内存中以环形缓冲保留最近若干份 [MetricSnapshot]:由编排层在每次采集后写入([record]),
 * 由只读 API 回看([recent])。作为单例 IOC [Service],写方([MetricOrchestrator])与读方
 * ([ProbeReadApiImpl])经注入共享**同一实例**,从而看到同一份近期历史。
 *
 * 每次写入读取当前有效容量，变化时按旧到新顺序迁移最近的记录。只有写方会分配新数组，
 * 读方始终从已经完整发布的缓冲快照中取数，不需要等待迁移完成。
 */
@Service
class MetricSnapshotBuffer {

    @Volatile
    private var buffer: RingBuffer<MetricSnapshot>? = null
    private var capacity = 0

    /** 只有异步采集写方在此串行化。保持最近的 capacity - 1 条旧记录，为新样本留一个空位。 */
    @Synchronized
    fun record(snapshot: MetricSnapshot) {
        val nextCapacity = resolveCapacity()
        val current = buffer
        if (current != null && nextCapacity == capacity) {
            current.add(snapshot)
            return
        }
        val next = RingBuffer<MetricSnapshot>(nextCapacity)
        current?.snapshot(nextCapacity - 1)?.asReversed()?.forEach(next::add)
        next.add(snapshot)
        capacity = nextCapacity
        buffer = next
    }

    /**
     * 获取最近的至多 [limit] 份指标快照,按"新 → 旧"顺序返回(下标 0 为最新)。
     *
     * @param limit 期望返回的最大条数。
     * @return 最近快照列表(新→旧);无数据或 [limit] 非正时为空列表。
     */
    fun recent(limit: Int): List<MetricSnapshot> = buffer?.snapshot(limit) ?: emptyList()

    /**
     * 获取缓冲内时间戳不早于 [sinceMs] 的指标快照,按"新 → 旧"顺序返回(M2 扩面)。
     *
     * 取缓冲当前全量快照(经 [RingBuffer.snapshot] 以当前已存数为上限,得新→旧一致视图)后,
     * 按 [MetricSnapshot.timestampMs] >= [sinceMs] 过滤。纯内存操作、不读盘:能回看的最早时刻
     * 受缓冲容量限制(早于最旧一份的数据不在缓冲内,自然不会返回)。
     *
     * @param sinceMs 时间下界(epoch 毫秒,含)。
     * @return 不早于 [sinceMs] 的快照列表(新→旧);无满足项时为空列表。
     */
    fun recentSince(sinceMs: Long): List<MetricSnapshot> =
        recent(Int.MAX_VALUE).filter { it.timestampMs >= sinceMs }

    /**
     * 解析环形缓冲容量:取 [ProbeConfig.historyCapacity],非正时兜底为默认容量(防止 [RingBuffer] 构造抛错)。
     *
     * @return 有效容量(恒为正)。
     */
    private fun resolveCapacity(): Int = ProbeConfig.historyCapacity().takeIf { it > 0 } ?: DEFAULT_HISTORY_CAPACITY

    private companion object {

        /**
         * 默认近期历史容量(份),配置缺失/非法时兜底。
         *
         * 按采集周期约 5 秒估算,360 份覆盖约 30 分钟近期历史。
         */
        private const val DEFAULT_HISTORY_CAPACITY = 360
    }
}
