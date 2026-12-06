package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [PropertiesTextEditor] 的纯文本行为。 */
class PropertiesTextEditorTest {

    private val sample = listOf(
        "#Minecraft server properties",
        "server-port=21001",
        "motd=A Minecraft Server",
        "online-mode=false",
        "view-distance=10",
    ).joinToString("\n")

    @Test
    fun `读取保留注释与顺序`() {
        val entries = PropertiesTextEditor(sample).entries(100)
        assertEquals(4, entries.size)
        assertEquals("21001", entries.first { it.path == "server-port" }.value)
        assertEquals("number", entries.first { it.path == "server-port" }.kind)
        assertEquals("boolean", entries.first { it.path == "online-mode" }.kind)
    }

    @Test
    fun `修改已有键不碰注释行`() {
        val editor = PropertiesTextEditor(sample)
        assertFalse(editor.set("motd", "Hello 世界"))
        val text = editor.render()
        assertTrue(text.startsWith("#Minecraft server properties"))
        assertTrue(text.contains("motd=Hello 世界"))
    }

    @Test
    fun `新建与删除`() {
        val editor = PropertiesTextEditor(sample)
        assertTrue(editor.set("difficulty", "hard"))
        assertTrue(editor.remove("view-distance"))
        val paths = PropertiesTextEditor(editor.render()).entries(100).map { it.path }
        assertTrue(paths.contains("difficulty"))
        assertFalse(paths.contains("view-distance"))
    }
}
