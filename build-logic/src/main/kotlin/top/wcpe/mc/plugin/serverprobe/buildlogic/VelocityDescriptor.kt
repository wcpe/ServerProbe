package top.wcpe.mc.plugin.serverprobe.buildlogic

import groovy.json.JsonSlurper
import java.io.Reader

/** 只检查插件自身与直接依赖的 id，忽略描述和其他元数据中的同名键。 */
internal object VelocityDescriptor {
    private val bukkitOnly = setOf("multicurrencyeconomy", "allininventorysync")

    fun verify(reader: Reader) {
        val plugin = JsonSlurper().parse(reader) as? Map<*, *> ?: error("Velocity 描述符必须是对象")
        id(plugin)
        val dependencies = plugin["dependencies"] ?: return
        check(dependencies is List<*>) { "Velocity 依赖声明必须是数组" }
        for (dependency in dependencies) {
            val name = id(dependency)
            check(name !in bukkitOnly) { "Velocity 不得声明 Bukkit 专属依赖 $name" }
        }
    }

    private fun id(entry: Any?): String {
        val value = (entry as? Map<*, *>)?.get("id") as? String ?: error("Velocity 描述符缺少 id")
        check(value.isNotBlank() && value == value.lowercase()) { "Velocity 插件及依赖 ID 必须非空且全小写 $value" }
        return value
    }
}
