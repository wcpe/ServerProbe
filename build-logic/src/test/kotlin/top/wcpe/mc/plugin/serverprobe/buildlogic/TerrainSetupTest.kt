package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

class TerrainSetupTest {
    @TempDir lateinit var dir: File

    @Test
    fun `自然地形复测只移动运行副本并保留监听配置`() {
        val saved = dir.resolve("terrain/world").apply { mkdirs() }
        saved.resolve("level.dat").writeText("地图")
        val config = dir.resolve("server.properties")
        config.writeText("level-type=minecraft:flat\nserver-port=25620\n")
        TerrainSetup().prepare("paper", dir)
        val options = Properties().apply { config.inputStream().use { load(it) } }
        assertEquals("minecraft:normal", options.getProperty("level-type"))
        assertEquals("25620", options.getProperty("server-port"))
        assertEquals("地图", dir.resolve("world/level.dat").readText())
        assertFalse(saved.exists())
    }

    @Test
    fun `缺少维度或已有世界时不移动任何地图`() {
        val root = dir.resolve("terrain")
        root.resolve("world").mkdirs()
        root.resolve("world/level.dat").writeText("待加载")
        assertThrows(IllegalStateException::class.java) { TerrainSetup().prepare("folia", dir) }
        assertFalse(dir.resolve("world").exists())
        dir.resolve("world").mkdirs()
        dir.resolve("world/level.dat").writeText("已有")
        assertThrows(IllegalStateException::class.java) { TerrainSetup().prepare("paper", dir) }
        assertEquals("已有", dir.resolve("world/level.dat").readText())
        assertEquals("待加载", root.resolve("world/level.dat").readText())
    }
}
