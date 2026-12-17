package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import org.bukkit.Location
import taboolib.platform.BukkitPlugin
import taboolib.platform.FoliaExecutor
import top.wcpe.mc.plugin.serverprobe.bukkit.thread.PlatformTaskScheduler

/**
 * Folia 的 region 调度实现（**Java 17 字节码**）。
 *
 * Folia 没有全局主线程：世界状态按 region 划分，在 global region 线程访问会抛
 * `IllegalStateException`。本实现经 taboolib 已封装的 [FoliaExecutor] 取 `RegionScheduler`，
 * 把任务提交到目标位置所属 region 的线程。
 *
 * ## 全部经由 taboolib 封装
 *
 * - 调度器实例：[FoliaExecutor.REGION_SCHEDULER]（taboolib 在静态初始化时一次性解析好）；
 * - 归属判断：`taboolib.platform.isOwnedByCurrentRegion`——它在非 Folia 环境自动退化为
 *   `Bukkit.isPrimaryThread()`，本类无须自己分支。
 *
 * ## 为什么能直接编译
 *
 * 引用的 scheduler API 类型（`io.papermc.paper.threadedregions.scheduler.*`）由
 * `cn.allinmc:folia-api` compileOnly 提供，运行期由服务端真类解析，不进发行 jar。
 *
 * ## 平台隔离
 *
 * 本类引用 Folia 专属类型，在 Paper/Spigot 上链接会失败。只在 `Folia.isFolia` 为 true 时
 * 由 `PlatformTaskSchedulerLoader` 按名装配。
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
        // 限定调用 taboolib 的顶层函数，避免与本方法同名导致递归
        runCatching { taboolib.platform.isOwnedByCurrentRegion(location) }.getOrDefault(false)
}
