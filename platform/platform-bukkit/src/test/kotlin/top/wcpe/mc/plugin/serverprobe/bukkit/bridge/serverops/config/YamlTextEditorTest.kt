package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/** [YamlTextEditor] 的标准库（SnakeYAML）读写行为：语义正确优先，排版规范化。 */
class YamlTextEditorTest {

    private val sample = listOf(
        "# 顶部注释",
        "settings:",
        "  bungeecord: false  # 行尾注释",
        "  save-user-cache-on-stop-only: true",
        "world-settings:",
        "  default:",
        "    view-distance: default",
        "    entity-tracking-range:",
        "      players: 48",
        "  nether:",
        "    view-distance: short",
    ).joinToString("\n")

    @Test
    @DisplayName("展开得到嵌套叶子路径")
    fun expandsNestedLeafPaths() {
        val entries = YamlTextEditor(sample).entries(100).associate { it.path to it.value }
        assertEquals("false", entries["settings.bungeecord"])
        assertEquals("true", entries["settings.save-user-cache-on-stop-only"])
        assertEquals("default", entries["world-settings.default.view-distance"])
        assertEquals("48", entries["world-settings.default.entity-tracking-range.players"])
        assertEquals("short", entries["world-settings.nether.view-distance"])
    }

    @Test
    @DisplayName("修改已有键后值正确且其余键保持")
    fun updatesExistingKeyAndKeepsOtherEntries() {
        val editor = YamlTextEditor(sample)
        val created = editor.set(listOf("settings", "bungeecord"), "true")
        assertFalse(created)
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("true", entries["settings.bungeecord"])
        assertEquals("true", entries["settings.save-user-cache-on-stop-only"])
        assertEquals("short", entries["world-settings.nether.view-distance"])
    }

    @Test
    @DisplayName("标准库写回不保留注释但 YAML 语义完整")
    fun rewriteNormalizesFormattingButKeepsSemantics() {
        val editor = YamlTextEditor(sample)
        editor.set(listOf("settings", "bungeecord"), "true")
        val rendered = editor.render()
        assertFalse(rendered.contains("# 顶部注释"), "标准库路线不保留注释，须如实固化该语义")
        val reparsed = YamlTextEditor(rendered).entries(100)
        assertEquals(reparsed.size, YamlTextEditor(sample).entries(100).size)
    }

    @Test
    @DisplayName("新建嵌套键会补齐父级")
    fun createsNestedKeyWithParents() {
        val editor = YamlTextEditor(sample)
        val created = editor.set(listOf("settings", "attribute", "max-health"), "2048")
        assertTrue(created)
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("2048", entries["settings.attribute.max-health"])
        assertEquals("false", entries["settings.bungeecord"])
    }

    @Test
    @DisplayName("类型化标量按 YAML 语义解析")
    fun scalarValuesParseToTypedYaml() {
        val editor = YamlTextEditor("root: {}")
        editor.set(listOf("root", "flag"), "true")
        editor.set(listOf("root", "count"), "42")
        editor.set(listOf("root", "name"), "\"a: b\"")
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("true", entries["root.flag"])
        assertEquals("42", entries["root.count"])
        assertEquals("a: b", entries["root.name"])
    }

    @Test
    @DisplayName("删除键连同子块一起移除")
    fun removesKeyWithChildren() {
        val editor = YamlTextEditor(sample)
        assertTrue(editor.remove(listOf("world-settings", "default", "entity-tracking-range")))
        val entries = YamlTextEditor(editor.render()).entries(100).map { it.path }
        assertFalse(entries.contains("world-settings.default.entity-tracking-range.players"))
        assertTrue(entries.contains("world-settings.nether.view-distance"))
    }

    @Test
    @DisplayName("不存在的键返回 false 而不是静默新增")
    fun missingKeyReturnsFalse() {
        val editor = YamlTextEditor(sample)
        assertFalse(editor.remove(listOf("settings", "missing")))
    }

    @Test
    @DisplayName("块列表作为完整列表读取")
    fun readsBlockList() {
        val editor = YamlTextEditor("aliases:\n- /say hello\n- /broadcast hello\nother: true")
        val entries = editor.entries(100).associate { it.path to it.value }
        assertEquals("[/say hello, /broadcast hello]", entries["aliases"])
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("删除列表键时连同列表项移除")
    fun removesBlockListItems() {
        val editor = YamlTextEditor("aliases:\n- /say hello\n- /broadcast hello\nother: true")
        assertTrue(editor.remove(listOf("aliases")))
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertFalse(entries.containsKey("aliases"))
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("空内联映射能展开后追加子键")
    fun expandsEmptyInlineMapForChildKey() {
        val editor = YamlTextEditor("settings: {}\nother: true")
        assertTrue(editor.set(listOf("settings", "attribute", "max-health"), "2048"))
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("2048", entries["settings.attribute.max-health"])
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("非空标量父级拒绝追加子键")
    fun rejectsChildUnderScalarParent() {
        val editor = YamlTextEditor("settings: false\nother: true")
        assertThrows(ServerOpsFailure::class.java) { editor.set(listOf("settings", "attribute"), "1") }
    }

    @Test
    @DisplayName("列表父级拒绝追加映射子键")
    fun rejectsChildUnderBlockListParent() {
        val editor = YamlTextEditor("profiles:\n- name: default\n  limit: 10\nother: true")
        assertThrows(ServerOpsFailure::class.java) { editor.set(listOf("profiles", "enabled"), "true") }
    }

    @Test
    @DisplayName("非空映射分组拒绝被标量覆盖")
    fun rejectsScalarOverwriteOfNonEmptyGroup() {
        val editor = YamlTextEditor("settings:\n  bungeecord: false\nother: true")
        assertThrows(ServerOpsFailure::class.java) { editor.set(listOf("settings"), "false") }
    }

    @Test
    @DisplayName("删除最后一个子键时一并清理空父级块")
    fun removesEmptyParentsAfterDeletingLastChild() {
        val editor = YamlTextEditor("serverops-e2e:\n  value: real-server\nother: true")

        assertTrue(editor.remove(listOf("serverops-e2e", "value")))
        val rendered = editor.render()

        assertFalse(rendered.contains("serverops-e2e"))
        assertTrue(YamlTextEditor(rendered).entries(100).any { it.path == "other" })
    }

    @Test
    @DisplayName("写回结果可被 SnakeYAML 重新解析")
    fun renderedOutputIsValidYaml() {
        val editor = YamlTextEditor(sample)
        editor.set(listOf("world-settings", "default", "view-distance"), "8")
        editor.remove(listOf("world-settings", "nether"))
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("8", entries["world-settings.default.view-distance"])
        assertFalse(entries.containsKey("world-settings.nether.view-distance"))
        assertEquals("false", entries["settings.bungeecord"])
    }
}
