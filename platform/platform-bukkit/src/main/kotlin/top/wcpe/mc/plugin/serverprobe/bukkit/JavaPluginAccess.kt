package top.wcpe.mc.plugin.serverprobe.bukkit

import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.lang.reflect.Field

/**
 * JavaPlugin 私有字段的受限反射入口（缓存唯一实现，禁止各处重抄）。
 *
 * 跨版本 Bukkit 适配层（compile classpath）上 `file`/`classLoader` 没有 public 访问器,
 * 只能字段反射;字段解析结果进程内不可变,故加载期一次性查找并缓存,
 * 运行期不再重复 `getDeclaredField`(反射查找必须缓存的硬规则)。
 * 字段缺失或安全管理器拒绝时解析为 null,调用方按降级处理。
 */
internal object JavaPluginAccess {

    private val fileField: Field? = resolveField("file")
    private val classLoaderField: Field? = resolveField("classLoader")

    private fun resolveField(name: String): Field? = runCatching {
        JavaPlugin::class.java.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    /** 插件 jar 文件;非 JavaPlugin 或字段不可用（目标不存在,区别于签名变化）时为 null。 */
    fun pluginFile(plugin: Plugin): File? {
        if (plugin !is JavaPlugin) return null
        val field = fileField ?: return null
        return runCatching { field.get(plugin) as? File }.getOrNull()
    }

    /** 插件 ClassLoader;非 JavaPlugin 或字段不可用时为 null。 */
    fun classLoader(plugin: Plugin): ClassLoader? {
        if (plugin !is JavaPlugin) return null
        val field = classLoaderField ?: return null
        return runCatching { field.get(plugin) as? ClassLoader }.getOrNull()
    }
}
