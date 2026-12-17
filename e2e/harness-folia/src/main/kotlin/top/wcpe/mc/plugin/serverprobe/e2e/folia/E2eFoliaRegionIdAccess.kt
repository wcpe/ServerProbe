package top.wcpe.mc.plugin.serverprobe.e2e.folia

import io.papermc.paper.threadedregions.TickRegionScheduler

/**
 * Folia 内部 region id 的 E2E 读取器（编译期直调，零反射）。
 *
 * 验收需要把公开快照里的 `foliaRegionId` 与负载任务实际所在 region 严格对应，
 * 唯一权威来源是 region tick 线程上的 `TickRegionScheduler.getCurrentRegion()`——
 * 它只在真实 region tick 线程内非空，且是服务端内部类型（paper-api 没有），
 * 故实现在本模块（compileOnly folia-server、Java 17），主 harness 直编译期调用、
 * 调用点由 Folia 平台门保护（非 Folia/旧版本服务器永不执行）。
 */
object E2eFoliaRegionIdAccess {

    /**
     * 当前 region tick 线程所属 region 的运行期 id。
     *
     * 只能在 `RegionScheduler` 任务的执行线程内调用；`ThreadedRegion.id` 是公开 final 字段。
     */
    @JvmStatic
    fun currentRegionId(): Long =
        requireNotNull(TickRegionScheduler.getCurrentRegion()) { "当前 region 线程未提供内部 region" }.id
}
