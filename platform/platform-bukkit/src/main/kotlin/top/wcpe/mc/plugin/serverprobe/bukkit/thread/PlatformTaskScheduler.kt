package top.wcpe.mc.plugin.serverprobe.bukkit.thread

import org.bukkit.Location

/**
 * 平台线程调度的**平台无关接口**（Java 8 可见）。
 *
 * Folia 的 `RegionScheduler` 位于 `io.papermc.paper.threadedregions.scheduler`，主模块（Java 8
 * 字节码）不能编译期引用。故把「在哪个线程执行」抽象成本接口，Folia 实现在独立子模块
 * `platform-bukkit-folia`（Java 17 编译，运行时按名装配）。
 *
 * 当前只需要 region 一种作用域——见 [PlatformThreadBridge] 的说明。
 */
interface PlatformTaskScheduler {

    /** 提交到 [location] 所属 region 的线程；普通 Bukkit 落主线程。 */
    fun submitRegion(location: Location, task: Runnable)

    /** 当前线程是否已身处 [location] 所属 region（普通 Bukkit 视为主线程判定）。 */
    fun isOwnedByCurrentRegion(location: Location): Boolean
}
