package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.junit.jupiter.api.Assertions.assertEquals
import kotlin.reflect.KClass

/**
 * 动作回执的键名契约断言工具。
 *
 * ## 为什么用反射核验字段名，而不是跑 `Json.encode` 比对字节
 *
 * 序列化后端 `Configuration.serialize` 依赖运行期 relocate 后的 nightconfig，
 * 裸单测类路径里不存在（见 core 模块 JsonFacadeTest 的既有结论），encode 的正确性
 * 由真机联调验证。但**键名兼容**这一半可以在单测里锁死：data class 序列化按字段名产出键，
 * 字段名就是键名——只要字段集合与契约键集合一致，字节键集合就一致。
 * 本工具断言的正是「字段名 == 契约键名」，防止重构时重命名字段无意间破坏面板。
 *
 * 实现上用 Java 反射 `declaredFields` 而非 `kotlin-reflect`：
 * 项目对新增依赖逐个确认，为零依赖不引入 kotlin-reflect；data class 的主构造器
 * 参数在 JVM 上就是声明字段，直接读 `declaredFields` 过滤掉合成字段即可。
 */
object ContractKeys {

    /** 断言 [type] 的 data class 字段名集合与 [expectedKeys] 完全一致（集合相等，顺序无关）。 */
    fun assertKeys(type: KClass<*>, expectedKeys: Set<String>) {
        val actual = type.java.declaredFields
            .filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(expectedKeys, actual, "${type.simpleName} 的字段集合与契约键集合不一致")
    }

    /** 断言 [type] 的字段名集合与 [expectedKeys] 完全一致（可变参数便捷重载）。 */
    fun assertKeys(type: KClass<*>, vararg expectedKeys: String) = assertKeys(type, expectedKeys.toSet())
}
