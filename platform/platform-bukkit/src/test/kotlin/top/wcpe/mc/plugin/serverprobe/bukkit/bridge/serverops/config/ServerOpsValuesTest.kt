package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/**
 * [ServerOpsValues] 的值编码规则。
 *
 * 重点是**换行注入**：值最终被拼进配置文件的某一行（`key: <值>`），一个含 `\n` 的值
 * 若不被拦下，就能分裂成多条配置行——等价于往 `server.properties` / `spigot.yml` 里
 * 写入任意配置项。这条路径由控制面板触发，值必须当作不可信输入。
 */
class ServerOpsValuesTest {

    /** 换行值必须被拒绝，而不是被悄悄写进配置（编辑器按行改写，转义改不回原文）。 */
    @Test
    @DisplayName("YAML 值含换行时拒绝")
    fun rejectsYamlValueWithNewline() {
        val attack = "0\nallow-flight=true"
        assertThrows(ServerOpsFailure::class.java) { ServerOpsValues.yamlScalar(attack, raw = false) }
    }

    /** `raw=true` 只表示「不加引号」，不表示「可以写多行」——同样必须拒绝。 */
    @Test
    @DisplayName("YAML raw 模式同样拒绝换行")
    fun rejectsYamlRawValueWithNewline() {
        val attack = "0\nmax-players=999"
        val failure = assertThrows(ServerOpsFailure::class.java) {
            ServerOpsValues.yamlScalar(attack, raw = true)
        }
        assertEquals("INVALID_PAYLOAD", failure.code)
    }

    /** 回车同样会断行（Windows 换行的一半），必须一并拒绝。 */
    @Test
    @DisplayName("YAML 值含回车时拒绝")
    fun rejectsYamlValueWithCarriageReturn() {
        assertThrows(ServerOpsFailure::class.java) {
            ServerOpsValues.yamlScalar("value\rx: 1", raw = false)
        }
    }

    /** `properties` 值原样传递——转义是 `java.util.Properties.store` 的职责，不再手写。 */
    @Test
    @DisplayName("properties 值原样传递由标准库负责转义")
    fun passesPropertiesValueThrough() {
        assertEquals("a\nb", ServerOpsValues.propertiesValue("a\nb"))
        assertEquals("a\\b", ServerOpsValues.propertiesValue("a\\b"))
        assertEquals("a\nb", ServerOpsValues.propertiesValue("a\nb"))
    }

    /** 常规单行值不受影响：数字、布尔、普通字符串仍按原规则编码。 */
    @Test
    @DisplayName("普通单行值编码不变")
    fun keepsNormalSingleLineEncoding() {
        assertEquals("42", ServerOpsValues.yamlScalar("42", raw = false))
        assertEquals("true", ServerOpsValues.yamlScalar("true", raw = false))
        assertEquals("\"\"", ServerOpsValues.yamlScalar("", raw = false))
        // 纯字母/空格命中「无需引号」分支，原样返回；含特殊字符才加引号。
        assertEquals("含 中文", ServerOpsValues.yamlScalar("含 中文", raw = false))
        assertEquals("\"a: b\"", ServerOpsValues.yamlScalar("a: b", raw = false))
        assertEquals("1.5", ServerOpsValues.propertiesValue(1.5))
        assertTrue(ServerOpsValues.yamlScalar("[1, 2]", raw = false).startsWith("["))
    }

    @Test
    @DisplayName("以 at 开头的 YAML 标量必须加引号")
    fun quotesYamlScalarStartingWithAt() {
        assertEquals("\"@home\"", ServerOpsValues.yamlScalar("@home", raw = false))
    }

    @Test
    @DisplayName("含逗号元素的列表写入后重新解析不拆项")
    fun listElementsWithCommasSurviveRoundtrip() {
        val source = listOf("/say a,b", "/broadcast hello")
        val encoded = ServerOpsValues.yamlScalar(source, raw = false)
        assertTrue(encoded.startsWith("["), "列表必须编成流式单行：$encoded")
        assertFalse(encoded.contains('\n'), "列表编码不允许换行")
        val reparsed = org.yaml.snakeyaml.Yaml(
            org.yaml.snakeyaml.constructor.SafeConstructor(org.yaml.snakeyaml.LoaderOptions())
        ).load<List<*>>(encoded)
        assertEquals(source, reparsed, "含逗号的元素不得被拆成两项")
    }

    @Test
    @DisplayName("列表中的非标量元素与换行字符串被拒绝")
    fun listRejectsNonScalarAndMultilineElements() {
        assertThrows(ServerOpsFailure::class.java) {
            ServerOpsValues.yamlScalar(listOf(mapOf("k" to "v")), raw = false)
        }
        assertThrows(ServerOpsFailure::class.java) {
            ServerOpsValues.yamlScalar(listOf("a\nb"), raw = false)
        }
    }
}
