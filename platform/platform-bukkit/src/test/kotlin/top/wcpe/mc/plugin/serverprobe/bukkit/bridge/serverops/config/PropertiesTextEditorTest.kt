package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** [PropertiesTextEditor] 的标准库（java.util.Properties）读写行为。 */
class PropertiesTextEditorTest {

    private val sample = listOf(
        "#Minecraft server properties",
        "server-port=21001",
        "motd=A Minecraft Server",
        "online-mode=false",
        "view-distance=10",
    ).joinToString("\n")

    @Test
    @DisplayName("读取展开全部键值并识别类型")
    fun readsAllEntries() {
        val entries = PropertiesTextEditor(sample).entries(100)
        assertEquals(4, entries.size)
        assertEquals("21001", entries.first { it.path == "server-port" }.value)
        assertEquals("number", entries.first { it.path == "server-port" }.kind)
        assertEquals("boolean", entries.first { it.path == "online-mode" }.kind)
    }

    @Test
    @DisplayName("修改已有键后值正确且写回可再解析")
    fun updatesExistingKeyAndRoundTrips() {
        val editor = PropertiesTextEditor(sample)
        assertFalse(editor.set("motd", "Hello World"))
        val entries = PropertiesTextEditor(editor.render()).entries(100)
        assertEquals("Hello World", entries.first { it.path == "motd" }.value)
        assertEquals("21001", entries.first { it.path == "server-port" }.value)
    }

    @Test
    @DisplayName("标准库写回不保留注释但语义完整")
    fun rewriteDropsCommentsButKeepsSemantics() {
        val editor = PropertiesTextEditor(sample)
        editor.set("server-port", "25565")
        val rendered = editor.render()
        assertFalse(rendered.contains("#Minecraft server properties"), "标准库路线不保留注释，须如实固化该语义")
        val entries = PropertiesTextEditor(rendered).entries(100)
        assertEquals(4, entries.size)
    }

    @Test
    @DisplayName("新建与删除")
    fun createsAndRemovesKeys() {
        val editor = PropertiesTextEditor(sample)
        assertTrue(editor.set("difficulty", "hard"))
        assertTrue(editor.remove("view-distance"))
        val paths = PropertiesTextEditor(editor.render()).entries(100).map { it.path }
        assertTrue(paths.contains("difficulty"))
        assertFalse(paths.contains("view-distance"))
    }

    @Test
    @DisplayName("值内换行由标准库转义且不产生注入行")
    fun multilineValueIsEscapedByLibrary() {
        val editor = PropertiesTextEditor(sample)
        editor.set("motd", "a\nb")
        val entries = PropertiesTextEditor(editor.render()).entries(100)
        assertEquals("a\nb", entries.first { it.path == "motd" }.value)
        assertEquals(4, entries.size, "换行必须被标准库转义，不得产生额外配置行")
    }
}
