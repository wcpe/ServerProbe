package top.wcpe.mc.plugin.serverprobe.bukkit.cpu

import top.wcpe.mc.plugin.serverprobe.bukkit.JavaPluginAccess
import org.bukkit.Bukkit
import org.bukkit.plugin.java.JavaPlugin
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import top.wcpe.mc.plugin.serverprobe.core.cpu.PluginClassLoaderRegistry
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.Service

/**
 * Bukkit 插件 ClassLoader 注册。
 *
 * 在 Bukkit 端把各插件的 ClassLoader 登记到 [PluginClassLoaderRegistry],
 * 供 core 的 [CpuAttributionSampler] 把线程栈帧归并到插件。
 *
 * 通过 `JavaPlugin.classLoader`反射取每个插件的 ClassLoader(旧版 Bukkit API
 * 无公开 getter,用反射安全获取;失败则跳过该插件,不影响整体)。
 *
 * 仅在 Bukkit 平台生效([PlatformSide]);作为 IOC [Service],初始化完成后注册。
 */
@Service
@PlatformSide(Platform.BUKKIT)
class BukkitPluginClassLoaderRegistrar {

    /** 插件 ClassLoader 注册表(core)。 */
    @Inject
    lateinit var registry: PluginClassLoaderRegistry

    /**
     * 依赖注入完成后遍历已加载插件并注册其 ClassLoader。
     */
    @PostConstruct
    fun register() {
        if (Platform.CURRENT != Platform.BUKKIT) return
        Bukkit.getPluginManager().plugins.forEach { plugin ->
            val loader = pluginClassLoader(plugin)
            if (loader != null) {
                registry.register(plugin.name, loader)
            }
        }
        ProbeLogger.info("已注册 ${registry.pluginNames().size} 个插件 ClassLoader(运行期 CPU 归因用)")
    }

    /** 取插件 ClassLoader,统一走 [JavaPluginAccess] 的缓存反射入口。 */
    private fun pluginClassLoader(plugin: org.bukkit.plugin.Plugin): ClassLoader? =
        JavaPluginAccess.classLoader(plugin)
}
