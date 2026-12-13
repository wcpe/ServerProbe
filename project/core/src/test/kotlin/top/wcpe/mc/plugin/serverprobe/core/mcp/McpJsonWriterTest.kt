package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** McpJsonWriter 输出契约测试：显式映射类型走快路径，bean 经 Gson 树序列化并复用同一套护栏。 */
class McpJsonWriterTest {

    /** 带真实字段的 bean（模拟指标模型对象：Java 记录形态，Gson 按字段序列化）。 */
    class FieldBean {
        @Suppress("unused")
        val name: String = BEAN_NAME

        @Suppress("unused")
        val count: Int = BEAN_COUNT

        private companion object {
            const val BEAN_NAME = "x"
            const val BEAN_COUNT = 7
        }
    }

    @Test
    @DisplayName("显式映射的 Map/基本类型输出正常编码")
    fun explicitMappedValuesEncode() {
        val encoded = McpJsonWriter.encode(linkedMapOf("a" to 1, "b" to listOf("x", null), "c" to mapOf("d" to true)))
        assertEquals("{\"a\":1,\"b\":[\"x\",null],\"c\":{\"d\":true}}", encoded)
    }

    @Test
    @DisplayName("bean 经 Gson 树序列化输出字段且数字保持整数格式")
    fun beanSerializesViaGsonTree() {
        val encoded = McpJsonWriter.encode(linkedMapOf("nested" to FieldBean()))
        assertTrue(encoded.contains("\"name\":\"x\""), "bean 字段必须出现在输出：$encoded")
        assertTrue(encoded.contains("\"count\":7"), "数字必须保持整数格式（Gson 树不复用 Double）：$encoded")
    }
}
