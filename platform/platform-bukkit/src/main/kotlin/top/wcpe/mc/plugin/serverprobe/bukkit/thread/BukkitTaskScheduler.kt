package top.wcpe.mc.plugin.serverprobe.bukkit.thread

import org.bukkit.Bukkit
import org.bukkit.Location
import taboolib.common.platform.function.submit

/**
 * 普通 Bukkit 的调度实现：region 作用域退化为「主线程」。
 *
 * 普通 Bukkit 只有单一主线程、没有 region 划分，`submitRegion` 落主线程即语义正确。
 * **Folia 上不要用本实现**——那里主线程语义不存在，应改用子模块的 `FoliaTaskScheduler`。
 */
class BukkitTaskScheduler : PlatformTaskScheduler {

    override fun submitRegion(location: Location, task: Runnable) {
        submit(async = false) { task.run() }
    }

    override fun isOwnedByCurrentRegion(location: Location): Boolean = Bukkit.isPrimaryThread()
}
