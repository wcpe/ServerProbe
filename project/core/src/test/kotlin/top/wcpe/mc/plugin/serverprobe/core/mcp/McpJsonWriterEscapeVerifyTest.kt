
package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class McpJsonWriterEscapeVerifyTest {
    @Test
    @DisplayName("全转义类型输出与逐字符参考实现一致")
    fun escapesMatchReference() {
        val input = "a\"b\\c\n\r\t\b\u000C\u0001\u001f 中文-end"
        val encoded = McpJsonWriter.encode(mapOf("k" to input))
        val expected = "{\"k\":\"a\\\"b\\\\c\\n\\r\\t\\b\\f\\u0001\\u001f 中文-end\"}"
        assertEquals(expected, encoded)
    }
}
