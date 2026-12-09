package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.TickData
import io.papermc.paper.threadedregions.TickRegions
import io.papermc.paper.threadedregions.ThreadedRegionizer
import net.minecraft.server.level.ServerLevel
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionReader

/**
 * [FoliaRegionReader] 的 Folia 实现——**编译期直调**服务端内部类型，零反射，**Java 8 字节码**。
 *
 * ## 为什么能直调且仍是 Java 8
 *
 * 这些内部类型不在任何公开 API 产物里，且 `TickData` 的嵌套类型是 `record`（Java 16+）——
 * Java 8 编译器无法引用其父类 `java.lang.Record`。故本模块的 `src/stub/java` 提供了
 * **同名同签名的编译期桩**（普通类，非 record）：编译通过、产物 major 52，
 * 运行期由 Folia 真类按相同描述符解析。
 *
 * 桩只参与编译，**不打包**（见 build.gradle.kts 的 stub source set 说明）。
 *
 * ## 线程安全性（均经 Folia 源码核实）
 *
 * - `ThreadedRegionizer.computeForAllRegions` 持 `regionLock.readLock()`，**任意线程安全**
 *   （官方 `CommandServerHealth` 即在命令线程枚举）；
 * - `RegionScheduleHandle.getTickReport*` 内部 `synchronized(this)`，线程安全；
 * - `RegionStats` 的三个计数器为 `AtomicInteger`（async-safe 只读，每 tick 由 region 线程刷新）；
 * - `region.getCenterChunk()` 每次对 owned chunks 排序，**非 O(1)**——调用方须按 region 缓存。
 *
 * ## 为什么用原生 TickData 而不是手工计时
 *
 * Folia 原生为每个 region 的 `RegionScheduleHandle` 维护 5 个时间窗（5s/15s/1m/5m/15m）的
 * `TickData`，其 `getTickReport*(currTimeNanos)` 返回权威的 per-region TPS/MSPT 分位与
 * utilisation——这正是 Folia 官方 `/tps`（server health）命令的数据口径。
 */
class FoliaRegionReaderImpl : FoliaRegionReader {

    override fun forEachRegion(world: World, consumer: (FoliaRegionReader.RegionSnapshot) -> Unit) {
        val worldName = world.name
        val serverLevel = serverLevelOf(world) ?: return
        serverLevel.regioniser.computeForAllRegions { region ->
            consumer(snapshotOf(region, worldName))
        }
    }

    override fun tickReport1m(handle: Any, nowNanos: Long): FoliaRegionReader.TickReport? {
        val data = handle as? TickRegions.TickRegionData ?: return null
        return runCatching { extractReport(data.regionSchedulingHandle.getTickReport1m(nowNanos)) }.getOrNull()
    }

    /** 经 CraftWorld 取 ServerLevel；CraftWorld 包名随版本变化，故不在编译期引用该类型。 */
    private fun serverLevelOf(world: World): ServerLevel? = runCatching {
        val getHandle = world.javaClass.getMethod("getHandle")
        getHandle.invoke(world) as? ServerLevel
    }.getOrNull()

    /** 组装单个 region 的只读快照。 */
    private fun snapshotOf(
        region: ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData>,
        worldName: String,
    ): FoliaRegionReader.RegionSnapshot {
        val data = region.data
        val stats = data.regionStats
        // 中心区块在 region 被 kill 后可能为 null——降级输出 null，不影响核心指标。
        val center = runCatching { region.centerChunk }.getOrNull()
        return FoliaRegionReader.RegionSnapshot(
            internalId = region.id,
            worldName = worldName,
            centerChunkX = center?.x,
            centerChunkZ = center?.z,
            playerCount = stats.playerCount,
            entityCount = stats.entityCount,
            chunkCount = stats.chunkCount,
            handle = data,
        )
    }

    /** 把 TickReportData 的嵌套结构摊平为纯数值。 */
    private fun extractReport(report: TickData.TickReportData): FoliaRegionReader.TickReport =
        FoliaRegionReader.TickReport(
            collectedTicks = report.collectedTicks(),
            utilisation = report.utilisation(),
            tpsAvg = report.tpsData().segmentAll().average(),
            tpsWorst5 = report.tpsData().segment5PercentWorst().average(),
            tpsWorst1 = report.tpsData().segment1PercentWorst().average(),
            msptAvg = report.timePerTickData().segmentAll().average() / NANOS_PER_MILLI,
            msptWorst5 = report.timePerTickData().segment5PercentWorst().average() / NANOS_PER_MILLI,
            msptWorst1 = report.timePerTickData().segment1PercentWorst().average() / NANOS_PER_MILLI,
        )

    private companion object {
        /** 纳秒/毫秒换算系数。 */
        const val NANOS_PER_MILLI = 1.0E6
    }
}
