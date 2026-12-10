package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** McpJsonWriter 输出契约测试：显式映射类型正常编码，未映射 bean 快速失败。 */
class McpJsonWriterTest {

    /** 任意 bean（模拟漏网的未映射模型对象）。 */
    class UnmappedBean {
        @Suppress("unused")
        fun getName(): String = BEAN_NAME

        private companion object {
            const val BEAN_NAME = "x"
        }
    }

    @Test
    @DisplayName("显式映射的 Map/基本类型输出正常编码")
    fun explicitMappedValuesEncode() {
        val encoded = McpJsonWriter.encode(linkedMapOf("a" to 1, "b" to listOf("x", null), "c" to mapOf("d" to true)))
        assertEquals("{\"a\":1,\"b\":[\"x\",null],\"c\":{\"d\":true}}", encoded)
    }

    @Test
    @DisplayName("未显式映射的 bean 触发快速失败并点名类型")
    fun unmappedBeanFailsFast() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            McpJsonWriter.encode(linkedMapOf("nested" to UnmappedBean()))
        }
        assertTrue(error.message?.contains("UnmappedBean") == true, "失败信息必须点名漏映射类型：${error.message}")
        assertTrue(error.message?.contains("显式字段映射") == true, "失败信息必须指引修复方向：${error.message}")
    }
}
