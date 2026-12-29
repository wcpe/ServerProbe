package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegionScheduler
import io.papermc.paper.threadedregions.TickRegions
import io.papermc.paper.threadedregions.ThreadedRegionizer
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionReader
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionReader.RegionSnapshot
import java.util.function.Consumer

private typealias FoliaRegion = ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>

/** 无玩家时跳过原生排序；活跃区域即使编号和区块数都没变，中心仍可能移动。 */
internal inline fun readActiveCenter(players: Int, read: () -> Pair<Int, Int>?): Pair<Int, Int>? =
    if (players > 0) read() else null

/**
 * 枚举时只固定本轮的计数及调度句柄。getCenterChunk 会通过 getOwnedChunks 再获取同一把
 * StampedLock 的读锁，必须等枚举返回再调用，以免与排队的写线程互相等待。
 * 区域引用仅在本轮使用，若此时区域已销毁，保留原计数并将中心留空。
 */
internal inline fun <R> forEachRegionSnapshot(
    enumerate: (Consumer<R>) -> Unit,
    crossinline capture: (R) -> RegionSnapshot,
    centerOf: (R) -> Pair<Int, Int>?,
    consumer: (RegionSnapshot) -> Unit,
) {
    val pending = ArrayList<Pair<R, RegionSnapshot>>()
    enumerate { region -> pending.add(region to capture(region)) }
    for ((region, snapshot) in pending) {
        val center = readActiveCenter(snapshot.playerCount) { centerOf(region) }
        consumer(if (center == null) snapshot else snapshot.copy(centerChunkX = center.first, centerChunkZ = center.second))
    }
}

/**
 * [FoliaRegionReader] 的唯一实现——**映射无关**，同一份字节码兼容 Mojang/Spigot 等任意映射。
 *
 * ## 映射无关设计
 *
 * 本类只编译期绑定 `io.papermc.paper.threadedregions` 补丁类型（`ThreadedRegionizer` /
 * `TickRegions` / `TickData`）——这是 Folia 自有包，不参与 Mojang↔Spigot 映射变换，成员名
 * 跨映射一致。唯一会穿过 `net.minecraft` 类型的「Bukkit 世界 → regionizer」与「region 中心
 * 区块坐标」两处，统一收口到 [FoliaRegionBridge] 的运行时成员解析（见其 KDoc 的映射表）。
 * 本类与 [FoliaRegionBridge] 的字节码均不含任何 `net/minecraft` 引用（单测 + 发行字节码扫描守护），
 * 因此不再需要按映射系拆多变体模块，也不依赖任何特定映射的编译产物形状。
 *
 * ## 线程安全性（均经 Folia 源码核实）
 *
 * - `ThreadedRegionizer.computeForAllRegions` 持 `regionLock.readLock()`，**任意线程安全**
 *   （官方 `CommandServerHealth` 即在命令线程枚举）；
 * - [FoliaTickReports] 在调度句柄锁内复制快照，锁外生成原生报告；
 * - `RegionStats` 的三个计数器为 `AtomicInteger`（async-safe 只读，每 tick 由 region 线程刷新）；
 * - 仅对有玩家的区域逐轮读取中心区块，排序与外部回调均在枚举读锁释放后执行。
 *
 * ## 失败语义
 *
 * 映射成员解析失败抛 [FoliaRegionAccessError]（[LinkageError] 子类），由采样循环捕获后
 * 一次性告警并熔断，绝不静默降级为空数据。
 */
class FoliaRegionReaderImpl : FoliaRegionReader {

    override fun forEachRegion(world: World, consumer: (RegionSnapshot) -> Unit) {
        val regioniser = FoliaRegionBridge.regioniserOf(world)
        val name = world.name
        forEachRegionSnapshot<FoliaRegion>(
            enumerate = regioniser::computeForAllRegions,
            capture = { region -> snapshotOf(region, name) },
            centerOf = FoliaRegionBridge::centerChunkOf,
            consumer = consumer,
        )
    }

    override fun tickReport1m(handle: Any, nowNanos: Long): FoliaRegionReader.TickReport? {
        val schedule = handle as TickRegionScheduler.RegionScheduleHandle
        // 窗口内无数据时报告为 null；链接错误仍须上抛给采样循环熔断。
        return FoliaTickReports.report(schedule, FoliaTickReports.Window.ONE, nowNanos)?.let(::extractReport)
    }

    /** 枚举读锁内取出统计与句柄，中心坐标在锁外补齐。 */
    private fun snapshotOf(region: FoliaRegion, worldName: String): RegionSnapshot {
        val data = region.data
        val stats = data.regionStats
        return RegionSnapshot(
            internalId = region.id,
            worldName = worldName,
            centerChunkX = null,
            centerChunkZ = null,
            playerCount = stats.playerCount,
            entityCount = stats.entityCount,
            chunkCount = stats.chunkCount,
            // 区域重组可替换数据中的调度句柄，必须在读锁内取出，锁外只调用句柄自身的同步方法。
            handle = data.regionSchedulingHandle,
        )
    }

    /** 把 TickReportData 的嵌套结构摊平为纯数值。 */
    private fun extractReport(report: TickData.TickReportData): FoliaRegionReader.TickReport {
        val tpsWorst = FoliaWorstSegmentAdapter.normalize(
            report.tpsData().segment5PercentWorst(),
            report.tpsData().segment1PercentWorst(),
        )
        val msptWorst = FoliaWorstSegmentAdapter.normalize(
            report.timePerTickData().segment5PercentWorst(),
            report.timePerTickData().segment1PercentWorst(),
        )
        return FoliaRegionReader.TickReport(
            collectedTicks = report.collectedTicks(),
            utilisation = report.utilisation(),
            tpsAvg = report.tpsData().segmentAll().average(),
            tpsWorst5 = tpsWorst.worst5.average(),
            tpsWorst1 = tpsWorst.worst1.average(),
            msptAvg = report.timePerTickData().segmentAll().average() / NANOS_PER_MILLI,
            msptWorst5 = msptWorst.worst5.average() / NANOS_PER_MILLI,
            msptWorst1 = msptWorst.worst1.average() / NANOS_PER_MILLI,
        )
    }

    private companion object {
        /** 纳秒/毫秒换算系数。 */
        const val NANOS_PER_MILLI = 1.0E6
    }
}
