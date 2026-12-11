package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class SlimAgentExtractorTest {

    @TempDir
    lateinit var directory: Path

    private fun writeFatJar(path: Path, entries: Map<String, ByteArray>) {
        JarOutputStream(Files.newOutputStream(path)).use { output ->
            entries.forEach { (name, bytes) ->
                output.putNextEntry(JarEntry(name))
                output.write(bytes)
                output.closeEntry()
            }
        }
    }

    private fun listEntries(path: Path): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        JarFile(path.toFile()).use { jar ->
            val entries = jar.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.isDirectory && entry.name != "META-INF/MANIFEST.MF") result[entry.name] = jar.getInputStream(entry).use { it.readBytes() }
            }
        }
        return result
    }

    @Test
    @DisplayName("提取仅含 agent 前缀条目且清单带完整 agent 属性")
    fun extractKeepsOnlyAgentEntries() {
        val fat = directory.resolve("fat.jar")
        writeFatJar(
            fat,
            mapOf(
                "top/wcpe/mc/plugin/serverprobe/agent/ProbeAgent.class" to byteArrayOf(1),
                "top/wcpe/mc/plugin/serverprobe/agent/ProbeAgentBridge.class" to byteArrayOf(2),
                "top/wcpe/mc/plugin/serverprobe/agent/shadow/asm/ClassReader.class" to byteArrayOf(3),
                "top/wcpe/mc/plugin/serverprobe/diagnostics/arthas/SubprocessAttachMain.class" to byteArrayOf(4),
                "top/wcpe/mc/plugin/serverprobe/api/ServerProbeAPI.class" to byteArrayOf(9),
                "top/wcpe/mc/plugin/serverprobe/core/agent/AgentDataReader.class" to byteArrayOf(8),
                "plugin.yml" to "name: ServerProbe".toByteArray(),
            ),
        )
        val output = directory.resolve("out").resolve("slim.jar")
        val result = SlimAgentExtractor.extract(fat, output)
        assertNotNull(result)
        val entries = listEntries(output)
        assertEquals(
            setOf(
                "top/wcpe/mc/plugin/serverprobe/agent/ProbeAgent.class",
                "top/wcpe/mc/plugin/serverprobe/agent/ProbeAgentBridge.class",
                "top/wcpe/mc/plugin/serverprobe/agent/shadow/asm/ClassReader.class",
                "top/wcpe/mc/plugin/serverprobe/diagnostics/arthas/SubprocessAttachMain.class",
            ),
            entries.keys,
        )
        JarFile(output.toFile()).use { jar ->
            val attributes = jar.manifest.mainAttributes
            assertEquals("top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent", attributes.getValue("Premain-Class"))
            assertEquals("top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent", attributes.getValue("Agent-Class"))
            assertEquals("true", attributes.getValue("Can-Retransform-Classes"))
            assertEquals("true", attributes.getValue("Can-Redefine-Classes"))
        }
        assertTrue(entries.getValue("top/wcpe/mc/plugin/serverprobe/agent/ProbeAgentBridge.class").contentEquals(byteArrayOf(2)))
    }

    @Test
    @DisplayName("fat jar 无 agent 条目时返回 null 且不产出文件")
    fun missingAgentEntriesReturnsNull() {
        val fat = directory.resolve("fat.jar")
        writeFatJar(fat, mapOf("plugin.yml" to byteArrayOf(1)))
        val output = directory.resolve("out").resolve("slim.jar")
        assertNull(SlimAgentExtractor.extract(fat, output))
        assertTrue(!Files.exists(output))
    }

    @Test
    @DisplayName("重复提取覆盖写成功且内容一致")
    fun repeatedExtractionOverwrites() {
        val fat = directory.resolve("fat.jar")
        writeFatJar(fat, mapOf("top/wcpe/mc/plugin/serverprobe/agent/ProbeAgent.class" to byteArrayOf(1)))
        val output = directory.resolve("out").resolve("slim.jar")
        assertNotNull(SlimAgentExtractor.extract(fat, output))
        assertNotNull(SlimAgentExtractor.extract(fat, output))
        assertEquals(setOf("top/wcpe/mc/plugin/serverprobe/agent/ProbeAgent.class"), listEntries(output).keys)
    }
}
