package top.wcpe.mc.plugin.serverprobe.core.json

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [ConfigJsonCodec.encode] 的单元测试。
 *
 * 编码路径整体走 Gson 后不再依赖运行期 nightconfig，裸单测可直测（issue #73 修复的副产物）。
 * 核心契约：①数据类**内部任意深度嵌套 Map 的键按字面写出**，点号不作层级分隔符——
 * 这是 issue #73 的缺陷本身；②数据类 null 字段省略不写，与既有落盘格式（nightconfig 语义）兼容；
 * ③顶层 Map/集合路径保留显式 null（serverops 回执契约）。
 */
class ConfigJsonCodecEncodeTest {

    /** 模拟 plugin.detail 权限 children 场景：嵌套 Map 键含点号（issue #73 原案例）。 */
    private data class PluginDetailStub(val name: String, val children: Map<String, Boolean>)

    /** 模拟落盘模型：可空字段为 null 时契约要求缺席（MetricSnapshot.proxy 语义）。 */
    private data class SnapshotStub(val schemaVersion: Int, val serverId: String, val proxy: String?)

    private data class NestedStub(val outer: InnerStub)

    private data class InnerStub(val rules: Map<String, Any?>)

    @Test
    fun `数据类嵌套Map的点号键按字面写出不分裂`() {
        val encoded = ConfigJsonCodec.encode(
            PluginDetailStub("foo", mapOf("foo.bar" to true, "foo.baz.qux" to false))
        )
        assertEquals("""{"name":"foo","children":{"foo.bar":true,"foo.baz.qux":false}}""", encoded)
    }

    @Test
    fun `数据类多层嵌套时内层Map键仍为字面键`() {
        val encoded = ConfigJsonCodec.encode(NestedStub(InnerStub(mapOf("a.b.c" to 1))))
        assertEquals("""{"outer":{"rules":{"a.b.c":1}}}""", encoded)
    }

    @Test
    fun `数据类null字段省略不写保持落盘兼容`() {
        val encoded = ConfigJsonCodec.encode(SnapshotStub(1, "srv-1", null))
        assertEquals("""{"schemaVersion":1,"serverId":"srv-1"}""", encoded)
        assertFalse(encoded.contains("proxy"), "null 字段必须缺席而非显式 null")
    }

    @Test
    fun `数据类非空可空字段正常写出`() {
        val encoded = ConfigJsonCodec.encode(SnapshotStub(1, "srv-1", "proxy-value"))
        assertTrue(encoded.contains(""""proxy":"proxy-value""""))
    }

    @Test
    fun `顶层Map路径保留显式null`() {
        val encoded = ConfigJsonCodec.encode(linkedMapOf("player" to null, "action" to "add"))
        assertEquals("""{"player":null,"action":"add"}""", encoded)
    }

    @Test
    fun `顶层Map的嵌套Map点号键按字面写出`() {
        val encoded = ConfigJsonCodec.encode(linkedMapOf("children" to mapOf("x.y" to true)))
        assertEquals("""{"children":{"x.y":true}}""", encoded)
    }

    @Test
    fun `集合与数组按JSON数组写出`() {
        assertEquals("""[1,2,3]""", ConfigJsonCodec.encode(listOf(1, 2, 3)))
        assertEquals("""["a","b"]""", ConfigJsonCodec.encode(arrayOf("a", "b")))
    }

    @Test
    fun `字符串内的控制字符被转义不写出真实换行`() {
        val encoded = ConfigJsonCodec.encode(linkedMapOf("motd" to "line1\nline2"))
        assertFalse(encoded.contains("\n"), "JSON 文本内不得出现真实换行字节")
        assertTrue(encoded.contains("\\n"), "换行须转义为两字符序列")
    }
}
