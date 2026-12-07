package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import org.bukkit.Bukkit
import org.bukkit.Location
import taboolib.platform.BukkitPlugin
import taboolib.platform.FoliaExecutor
import top.wcpe.mc.plugin.serverprobe.bukkit.thread.PlatformTaskScheduler

/**
 * Folia 的 region 调度实现。
 *
 * Folia 没有全局主线程：世界状态按 region 划分，在 global region 线程访问会抛
 * `IllegalStateException`。本实现经 taboolib 已封装的 [FoliaExecutor] 取 `RegionScheduler`
 * （不自建反射），把任务提交到目标位置所属 region 的线程。
 *
 * ## 平台隔离
 *
 * 本类引用 `io.papermc.paper.threadedregions.scheduler.*`，在 Paper/Spigot 上链接会失败。
 * 只在 `Folia.isFolia` 为 true 时由 `PlatformTaskSchedulerLoader` 按名装配。
 */
class FoliaTaskScheduler : PlatformTaskScheduler {

    override fun submitRegion(location: Location, task: Runnable) {
        val scheduler = FoliaExecutor.REGION_SCHEDULER
        val plugin = runCatching { BukkitPlugin.getInstance() }.getOrNull()
        if (scheduler == null || plugin == null) {
            // 调度器尚未初始化（极早期）或插件实例缺失：退回 taboolib 全局语义
            taboolib.common.platform.function.submit(async = false) { task.run() }
            return
        }
        scheduler.run(plugin, location) { task.run() }
    }

    override fun isOwnedByCurrentRegion(location: Location): Boolean =
        runCatching { Bukkit.isOwnedByCurrentRegion(location) }.getOrDefault(false)
}
