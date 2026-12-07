package top.wcpe.mc.plugin.serverprobe.bukkit.thread

import taboolib.platform.Folia
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

/**
 * [PlatformTaskScheduler] 的运行时装配点。
 *
 * ## 按名加载的理由
 *
 * Folia 实现引用 `io.papermc.paper.threadedregions.scheduler.*`，在主模块（Java 8 字节码）里
 * 编译期不可见，且其 class 在 Paper/Spigot 上链接会失败。故只能按名装配：实现类由独立子模块
 * `platform:platform-bukkit-folia` 提供（Java 17 编译），非 Folia 平台根本不加载它。
 *
 * **这不是「用反射调 API」**：拿到实例后所有调用走 [PlatformTaskScheduler] 接口虚方法分派；
 * `Class.forName` 仅用于「类可能不存在」这一处的加载决策。
 */
object PlatformTaskSchedulerLoader {

    private const val FOLIA_IMPL = "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaTaskScheduler"
    private const val BUKKIT_IMPL = "top.wcpe.mc.plugin.serverprobe.bukkit.thread.BukkitTaskScheduler"

    /** 装配失败原因（供 WARN 输出）；成功时为 null。 */
    @Volatile
    var lastLoadError: String? = null
        private set

    /**
     * 已装配的调度器；未装配或装配失败时为 null。
     *
     * 为 null 时 [PlatformThreadBridge] 退回「调用线程直接执行」——与改造前行为一致。
     */
    @Volatile
    var scheduler: PlatformTaskScheduler? = null
        private set

    /**
     * 装配调度器；幂等，可重复调用。
     *
     * @param isFolia 调用方传入的 `Folia.isFolia` 探测结果，避免本类再探测一次。
     */
    @Synchronized
    fun load(isFolia: Boolean): PlatformTaskScheduler? {
        scheduler?.let { return it }
        val bukkit = newInstance(BUKKIT_IMPL)
        val resolved = if (isFolia) {
            newInstance(FOLIA_IMPL).also { folia ->
                if (folia == null) {
                    ProbeLogger.warn(
                        "Folia 线程调度器装配失败，region 操作退回全局（世界状态读取可能报线程错误）：$lastLoadError"
                    )
                }
            } ?: bukkit
        } else {
            bukkit
        }
        scheduler = resolved
        return resolved
    }

    private fun newInstance(className: String): PlatformTaskScheduler? = runCatching {
        Class.forName(className).getDeclaredConstructor().newInstance() as PlatformTaskScheduler
    }.onFailure { error ->
        lastLoadError = "${error.javaClass.simpleName}: ${error.message}"
    }.getOrNull()
}
