package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
    fun `展开得到嵌套叶子路径`() {
        val entries = YamlTextEditor(sample).entries(100).associate { it.path to it.value }
        assertEquals("false", entries["settings.bungeecord"])
        assertEquals("true", entries["settings.save-user-cache-on-stop-only"])
        assertEquals("default", entries["world-settings.default.view-distance"])
        assertEquals("48", entries["world-settings.default.entity-tracking-range.players"])
        assertEquals("short", entries["world-settings.nether.view-distance"])
    }

    @Test
    fun `修改已有键只改那一行并保留注释`() {
        val editor = YamlTextEditor(sample)
        val created = editor.set(listOf("settings", "bungeecord"), "true")
        assertFalse(created)
        val text = editor.render()
        assertTrue(text.contains("  bungeecord: true  # 行尾注释"))
        assertTrue(text.contains("# 顶部注释"))
        assertTrue(text.contains("  nether:"))
    }

    @Test
    fun `新建嵌套键会补齐父级`() {
        val editor = YamlTextEditor(sample)
        val created = editor.set(listOf("settings", "attribute", "max-health"), "2048")
        assertTrue(created)
        val entries = YamlTextEditor(editor.render()).entries(100).associate { it.path to it.value }
        assertEquals("2048", entries["settings.attribute.max-health"])
        assertEquals("false", entries["settings.bungeecord"])
    }

    @Test
    fun `删除键连同子块一起移除`() {
        val editor = YamlTextEditor(sample)
        assertTrue(editor.remove(listOf("world-settings", "default", "entity-tracking-range")))
        val entries = YamlTextEditor(editor.render()).entries(100).map { it.path }
        assertFalse(entries.contains("world-settings.default.entity-tracking-range.players"))
        assertTrue(entries.contains("world-settings.nether.view-distance"))
    }

    @Test
    fun `不存在的键返回 false 而不是静默新增`() {
        val editor = YamlTextEditor(sample)
        assertFalse(editor.remove(listOf("settings", "missing")))
    }
}
