package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.junit.jupiter.api.Assertions.assertEquals
import kotlin.reflect.KClass

/**
 * 动作回执的键名契约断言工具。
 *
 * ## 为什么用反射核验字段名，而不是跑 `Json.encode` 比对字节
 *
 * 线上键由 ServerOpsJson 显式 writer 逐字段展开产出；生产编码器路径（Gson）的字节键
 * 正确性由 ServerOpsJsonTest 与真机联调验证。本工具锁死 writer 的**输入侧**：
 * data class 字段名集合与契约键集合一致，writer 才能逐字段写出契约键——
 * 防止重构时重命名/增删字段无意间破坏面板，或新增字段后忘记登记 writer。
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
