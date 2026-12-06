package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/** [YamlTextEditor] 的纯文本行为：改一行不碰其余字节。 */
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
    @DisplayName("修改已有键只改那一行并保留注释")
    fun updatesExistingLineAndKeepsComment() {
        val editor = YamlTextEditor(sample)
        val created = editor.set(listOf("settings", "bungeecord"), "true")
        assertFalse(created)
        val text = editor.render()
        assertTrue(text.contains("  bungeecord: true  # 行尾注释"))
        assertTrue(text.contains("# 顶部注释"))
        assertTrue(text.contains("  nether:"))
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
    @DisplayName("同缩进 YAML 列表能作为完整列表读取")
    fun readsSameIndentBlockList() {
        val editor = YamlTextEditor("aliases:\n- /say hello\n- /broadcast hello\nother: true")
        val entries = editor.entries(100).associate { it.path to it.value }
        assertEquals("[/say hello, /broadcast hello]", entries["aliases"])
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("删除同缩进列表时连同列表项移除")
    fun removesSameIndentBlockListItems() {
        val editor = YamlTextEditor("aliases:\n- /say hello\n- /broadcast hello\nother: true")
        assertTrue(editor.remove(listOf("aliases")))
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertFalse(entries.containsKey("aliases"))
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("拒绝用标量覆盖块列表且不产生半行 YAML")
    fun rejectsScalarOverwriteOfBlockList() {
        val original = "aliases:\n- /say hello\nother: true"
        val editor = YamlTextEditor(original)
        assertThrows(ServerOpsFailure::class.java) { editor.set(listOf("aliases"), "[/say changed]") }
        assertEquals(original, editor.render())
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
        val original = "settings: false\nother: true"
        val editor = YamlTextEditor(original)
        assertThrows(ServerOpsFailure::class.java) { editor.set(listOf("settings", "attribute"), "1") }
        assertEquals(original, editor.render())
    }

    @Test
    @DisplayName("读取块列表时跳过注释后的后续条目")
    fun readsListItemsAfterComments() {
        val editor = YamlTextEditor("aliases:\n- one\n# 分组注释\n- two\nother: true")
        val entries = editor.entries(100).associate { it.path to it.value }
        assertEquals("[one, two]", entries["aliases"])
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("删除同缩进列表时注释后的剩余项不会并入前一列表")
    fun removesListItemsAfterComments() {
        val text = "first:\n- one\nsecond:\n- two\n# 分组注释\n- three\nother: true"
        val editor = YamlTextEditor(text)
        assertTrue(editor.remove(listOf("second")))
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("[one]", entries["first"])
        assertFalse(entries.containsKey("second"))
        assertEquals("true", entries["other"])
    }

    @Test
    @DisplayName("列表父级拒绝追加映射子键")
    fun rejectsChildUnderBlockListParent() {
        val original = "profiles:\n- name: default\n  limit: 10\nother: true"
        val editor = YamlTextEditor(original)
        assertThrows(ServerOpsFailure::class.java) { editor.set(listOf("profiles", "enabled"), "true") }
        assertEquals(original, editor.render())
    }

    @Test
    @DisplayName("删除列表块时保留外层文件级注释")
    fun keepsOuterCommentWhileRemovingListBlock() {
        val text = "legacy:\n- version\n# 此文件由部署脚本同步\n- help\nother: true"
        val editor = YamlTextEditor(text)

        assertTrue(editor.remove(listOf("legacy")))
        val rendered = editor.render()

        assertTrue(rendered.contains("# 此文件由部署脚本同步"))
        assertTrue(rendered.contains("other: true"))
        assertFalse(YamlTextEditor(rendered).entries(100).any { it.path == "legacy" })
    }

    @Test
    @DisplayName("删除最后一个子键时一并清理空父级块")
    fun removesEmptyParentsAfterDeletingLastChild() {
        val editor = YamlTextEditor("serverops-e2e:\n  value: real-server\nother: true")

        assertTrue(editor.remove(listOf("serverops-e2e", "value")))
        val rendered = editor.render()

        assertFalse(rendered.contains("serverops-e2e:"))
        assertTrue(rendered.contains("other: true"))
    }
}
