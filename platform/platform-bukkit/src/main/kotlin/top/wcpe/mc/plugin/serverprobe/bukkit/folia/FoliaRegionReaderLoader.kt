package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import taboolib.platform.Folia
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

/**
 * [FoliaRegionReader] 的运行时装配点。
 *
 * ## 这里是全项目唯一「按名加载 Folia 实现」的地方
 *
 * Folia 实现类引用了 `ThreadedRegionizer` / `TickData` 等**服务端内部类型**，在 Paper/Spigot 上
 * 链接即失败。故不能由本模块直接引用，只能按名装配：先经 [Folia.isFolia]（taboolib 的启动期
 * 探测）确认平台，再 `Class.forName` 加载实现类。
 *
 * **这不是「用反射调 API」**：拿到实例后所有调用都走 [FoliaRegionReader] 接口的虚方法分派，
 * 与普通对象调用无异；`Class.forName` 仅用于「类可能不存在」这一处的加载决策。
 *
 * ## 映射无关
 *
 * 实现只有 [IMPLEMENTATION_CLASS] 一个：它只编译期绑定 `io.papermc.paper.threadedregions`
 * 补丁类型（跨映射同名），少数必须经过 `net.minecraft` 的接触点（世界句柄、regionizer 字段、
 * 中心区块坐标）在实现内部按运行时成员解析，因此同一份字节码覆盖 Mojang/Spigot 等任意映射，
 * 无需在装配时探测映射系或准备多个变体。
 *
 * ## 失败语义
 *
 * 任何一步失败都返回 null 并记录原因，绝不抛出——region 指标是增强信息，取不到不应影响探针本体。
 */
object FoliaRegionReaderLoader {

    /** 唯一实现类；由 `platform:platform-bukkit-folia` 模块提供。 */
    private const val IMPLEMENTATION_CLASS =
        "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaRegionReaderImpl"

    /** 装配失败原因（供一次性 WARN 输出）；成功或未尝试时为 null。 */
    @Volatile
    var lastLoadError: String? = null
        private set

    /**
     * 装配读取器；非 Folia 平台或实现不可用时返回 null。
     *
     * 幂等：重复调用会重复加载类（JVM 有类缓存，代价可忽略），但调用方应只装配一次。
     */
    fun load(): FoliaRegionReader? {
        // 平台门：非 Folia 直接返回，绝不触碰 Folia 类型
        if (!Folia.isFolia) {
            lastLoadError = "当前平台不是 Folia"
            return null
        }
        return runCatching {
            val type = Class.forName(IMPLEMENTATION_CLASS)
            val instance = type.getDeclaredConstructor().newInstance()
            instance as? FoliaRegionReader
                ?: error("$IMPLEMENTATION_CLASS 未实现 FoliaRegionReader")
        }.onFailure { error ->
            lastLoadError = "${error.javaClass.simpleName}: ${error.message}"
            ProbeLogger.warn("Folia region 读取器装配失败（region 指标将不可用）：$lastLoadError")
        }.getOrNull()
    }
}
