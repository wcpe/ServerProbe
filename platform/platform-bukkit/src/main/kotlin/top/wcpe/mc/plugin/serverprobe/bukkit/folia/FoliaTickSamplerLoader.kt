package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import top.wcpe.mc.plugin.serverprobe.api.sampler.ServerTickSampler
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

/**
 * Folia 全局 tick 采样器的运行时装配点。
 *
 * 与 [FoliaRegionReaderLoader] 同理：实现类引用 `RegionizedServer` / `TickRegionScheduler`
 * 等服务端内部类型，在 Paper/Spigot 上链接即失败，只能在确认平台后按名加载。
 * **这不是「用反射调 API」**：拿到实例后所有调用都走 [ServerTickSampler] 接口的虚方法分派；
 * `Class.forName` 仅用于「类可能不存在」这一处的加载决策。
 *
 * 任何一步失败都返回 null 并记录原因，由调用方降级——全局 tick 是展示性指标，
 * 取不到不应影响探针本体。
 */
object FoliaTickSamplerLoader {

    /** 实现类的全限定名；由 `platform:platform-bukkit-folia` 模块提供。 */
    private const val IMPLEMENTATION_CLASS =
        "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaGlobalTickSampler"

    /** 装配失败原因（供一次性 WARN 输出）；成功或未尝试时为 null。 */
    @Volatile
    var lastLoadError: String? = null
        private set

    /**
     * 装配全局 tick 采样器；实现不可用时返回 null。
     *
     * 调用方（[top.wcpe.mc.plugin.serverprobe.bukkit.sampler.TickSamplerFactory]）已用
     * `Folia.isFolia` 做过平台门，本方法不再重复探测。
     */
    fun load(): ServerTickSampler? = runCatching {
        Class.forName(IMPLEMENTATION_CLASS)
            .getDeclaredConstructor()
            .newInstance() as? ServerTickSampler
            ?: error("$IMPLEMENTATION_CLASS 未实现 ServerTickSampler")
    }.onFailure { error ->
        lastLoadError = "${error.javaClass.simpleName}: ${error.message}"
        ProbeLogger.warn("Folia 全局 tick 采样器装配失败（全局 TPS/MSPT 将降级 N/A）：$lastLoadError")
    }.getOrNull()
}
