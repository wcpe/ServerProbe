package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegionScheduler.RegionScheduleHandle
import io.papermc.paper.threadedregions.TickRegionScheduler.TickTime
import java.lang.reflect.Field
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * 原生 getTickReport* 在调度句柄的监视器内整理并排序整个窗口。tick 的开始和结束
 * 也要获取该监视器。这里只在锁内复制不可变 TickTime 引用和当前 tick，随后由独立的
 * TickData 生成同口径报告。绝不修改服务端的队列，也不把快照保留到下一轮。
 */
internal object FoliaTickReports {
    private val times = TickData::class.java.getDeclaredField("timeData").apply {
        if (type != ArrayDeque::class.java || !trySetAccessible()) {
            throw FoliaRegionAccessError("无法读取 Folia TickData.timeData")
        }
    }
    private val adjust = RegionScheduleHandle::class.java.getDeclaredMethod(
        "adjustCurrentTickData", java.lang.Long.TYPE,
    ).apply {
        if (returnType != TickTime::class.java || !trySetAccessible()) {
            throw FoliaRegionAccessError("无法读取 Folia 当前 tick")
        }
    }

    enum class Window(val minutes: Long) {
        ONE(1), FIVE(5), FIFTEEN(15);

        val field: Field = RegionScheduleHandle::class.java.getDeclaredField("tickTimes${minutes}m").apply {
            if (type != TickData::class.java || !trySetAccessible()) {
                throw FoliaRegionAccessError("无法读取 Folia 的 $name 窗口")
            }
        }
    }

    fun report(handle: RegionScheduleHandle, window: Window, now: Long): TickData.TickReportData? {
        // 每个窗口由句柄的 final 字段持有，队列内容必须在句柄锁内读取。
        val source = window.field.get(handle) as TickData
        val copy = TickData(TimeUnit.MINUTES.toNanos(window.minutes))
        val running = snapshot(handle, source, copy) { adjust.invoke(handle, now) as TickTime? }
        return copy.generateTickReport(running, now)
    }

    /** 新窗口已经分配，锁内只有一次队列复制和对当前 tick 的取样。 */
    internal fun snapshot(lock: Any, source: TickData, copy: TickData, current: () -> TickTime?): TickTime? {
        val entries = entriesOf(source)
        val active: TickTime?
        val snapshot = synchronized(lock) {
            active = current()
            entries.clone()
        }
        entriesOf(copy).addAll(snapshot)
        return active
    }

    @Suppress("UNCHECKED_CAST")
    private fun entriesOf(data: TickData): ArrayDeque<TickTime> = times.get(data) as ArrayDeque<TickTime>
}
