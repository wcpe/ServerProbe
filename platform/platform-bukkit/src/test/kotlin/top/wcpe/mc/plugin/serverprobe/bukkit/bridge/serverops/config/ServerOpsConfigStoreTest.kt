package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** [ServerOpsConfigStore] 的文件写回语义。 */
class ServerOpsConfigStoreTest {

    @TempDir
    lateinit var directory: File

    private lateinit var store: ServerOpsConfigStore

    @BeforeEach
    fun useServerDirectory() {
        store = ServerOpsConfigStore(directory)
    }

    @Test
    fun `两个服务端目录的同名文件与备份相互隔离`(@TempDir other: File) {
        val name = "server.properties"
        File(directory, name).writeText("max-players=8\n")
        File(other, name).writeText("max-players=16\n")
        val second = ServerOpsConfigStore(other)

        val receipt = store.set(name, "max-players", "32", true)

        assertEquals("32", store.read(name).entries.single().value)
        assertEquals("16", second.read(name).entries.single().value)
        assertTrue(File(directory, receipt.backup).isFile)
        assertEquals(listOf(name), other.listFiles()?.map { it.name })
    }

    @Test
    @DisplayName("并发写入同一配置文件不会丢失已确认的修改")
    fun concurrentWritesDoNotLoseConfirmedChanges() {
        File(directory, "bukkit.yml").writeText("first: false\nsecond: false\n", Charsets.UTF_8)
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(1)
        try {
            val one = pool.submit<Any> {
                ready.await()
                store.set("bukkit.yml", "first", "true", true)
            }
            val two = pool.submit<Any> {
                ready.await()
                store.set("bukkit.yml", "second", "true", true)
            }
            ready.countDown()
            one.get(5, TimeUnit.SECONDS)
            two.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        val entries = store.read("bukkit.yml").entries
        val values = entries.associate { it.path to it.value }
        assertEquals("true", values["first"])
        assertEquals("true", values["second"])
        val backups = directory.listFiles { candidate -> candidate.isFile && candidate.name.startsWith("bukkit.yml.bak-") }
            ?: emptyArray()
        assertTrue(backups.size >= 2, "同一秒内的两次写入也必须各自留下备份")
    }

    @Test
    @DisplayName("同一毫秒内的备份文件名仍按创建顺序排序")
    fun backupNamesRemainOrderedWithinSameMillisecond() {
        File(directory, "bukkit.yml").writeText("value: false\n", Charsets.UTF_8)

        val names = (1..6).map {
            store.set("bukkit.yml", "value", "true", true).backup
        }

        assertEquals(names.sorted(), names, "备份名必须按创建顺序单调递增，清理才不会误删较新备份")
    }

    @Test
    @DisplayName("POSIX 文件权限在替换写盘后保留")
    fun posixPermissionsSurviveReplacement() {
        val file = File(directory, "bukkit.yml")
        file.writeText("first: false\n", Charsets.UTF_8)
        val permissions = runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull() ?: return
        store.set("bukkit.yml", "first", "true", true)
        assertEquals(permissions, Files.getPosixFilePermissions(file.toPath()))
        val saved = YamlConfiguration().apply { load(file) }
        assertEquals(true, saved.get("first"))
    }

    @Test
    @DisplayName("UTF-8 保存的 server.properties 修改无关键后中文 MOTD 不乱码")
    fun utf8PropertiesKeepChineseMotdWhenEditingOtherKeys() {
        val file = File(directory, "server.properties")
        // 新版服务端以 UTF-8 原样保存中文。
        file.writeText("motd=世界\nmax-players=20\n", Charsets.UTF_8)

        store.set("server.properties", "max-players", "32", true)

        // 写回应为标准转义 ASCII；按新版服务端严格 UTF-8 读取方式解析必须还原中文。
        val written = file.readBytes()
        val props = java.util.Properties()
        props.load(java.io.ByteArrayInputStream(written))
        assertEquals("世界", props.getProperty("motd"), "编辑其他键不得写坏 UTF-8 原文里的中文 MOTD")
        assertEquals("32", props.getProperty("max-players"))
    }

    @Test
    @DisplayName("旧版转义格式的 server.properties 修改无关键后 MOTD 保持原值")
    fun legacyEscapedPropertiesKeepMotdWhenEditingOtherKeys() {
        val file = File(directory, "server.properties")
        // 旧版服务端的标准转义格式（纯 ASCII）。
        file.writeText("motd=\\u4e16\\u754c\nmax-players=20\n", Charsets.US_ASCII)

        store.set("server.properties", "max-players", "32", true)

        val props = java.util.Properties()
        props.load(java.io.ByteArrayInputStream(file.readBytes()))
        assertEquals("世界", props.getProperty("motd"))
        assertEquals("32", props.getProperty("max-players"))
    }
}
