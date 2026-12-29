package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import org.bukkit.World

/**
 * Folia region 数据读取的**平台无关接口**（Java 8 可见）。
 *
 * ## 为什么要有这一层
 *
 * Folia 的 region 指标来自服务端内部类型（`ThreadedRegionizer` / `TickRegions` / `TickData`），
 * 而 `TickData` 的嵌套类型是 `record`（Java 16+ 特性）。本模块的发行目标是 **Java 8 字节码**
 * （要兼容 1.8–1.21 全矩阵服务端），Java 8 编译器无法引用 record 类型——这是编译器硬限制。
 *
 * 因此把「读取」抽象成这个接口（只用 Java 8 能表达的类型：Long/Int/Double/String），
 * 真正的实现放在独立子模块 `platform:platform-bukkit-folia`（Java 17 编译，只在 Folia 上加载）。
 * 装配走 [FoliaRegionReaderLoader]：非 Folia 平台返回 null，绝不触碰 Folia 类型。
 *
 * 这符合架构规范「Java 8 核心绝不反向依赖高版本模块产物，只经接口 + 运行时装配」。
 */
interface FoliaRegionReader {

    /**
     * 枚举指定世界的全部 region，对每个执行 [consumer]。
     *
     * 在 regionizer 的枚举读锁内固定统计与调度句柄，释放读锁后再读取中心并同步执行回调。
     */
    fun forEachRegion(world: World, consumer: (RegionSnapshot) -> Unit)

    /**
     * 读取 region 最近 1 分钟窗口的 tick 报告；不可用时返回 null。
     *
     * @param handle [RegionSnapshot.handle] 给出的不透明句柄（实现方自行转型）。
     */
    fun tickReport1m(handle: Any, nowNanos: Long): TickReport?

    /**
     * 单个 region 的一次性只读快照。
     *
     * @property internalId regionizer 的 region id（与官方日志/故障隔离口径一致）。
     * @property worldName bukkit 世界名。
     * @property centerChunkX/Z 区域中心区块坐标；无人区域跳过计算，销毁等瞬态也可为 null。
     * @property playerCount/entityCount/chunkCount 最近 tick 刷新的 region 统计。
     * @property handle 不透明句柄，供后续 [tickReport1m] 使用。
     */
    data class RegionSnapshot(
        val internalId: Long,
        val worldName: String,
        val centerChunkX: Int?,
        val centerChunkZ: Int?,
        val playerCount: Int,
        val entityCount: Int,
        val chunkCount: Int,
        val handle: Any,
    )

    /** per-region tick 报告（纯数值，脱离 record 类型）。 */
    data class TickReport(
        val collectedTicks: Int,
        val utilisation: Double,
        /** TPS：all/最差5%/最差1% 分段的均值（ticks/秒）。 */
        val tpsAvg: Double,
        val tpsWorst5: Double,
        val tpsWorst1: Double,
        /** MSPT：all/最差5%/最差1% 分段的均值（毫秒）。 */
        val msptAvg: Double,
        val msptWorst5: Double,
        val msptWorst1: Double,
    )
}
