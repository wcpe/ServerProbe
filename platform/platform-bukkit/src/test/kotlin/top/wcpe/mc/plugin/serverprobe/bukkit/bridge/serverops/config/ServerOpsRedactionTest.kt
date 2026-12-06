package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/** [ServerOpsRedaction] 与配置读写链路的脱敏行为。 */
class ServerOpsRedactionTest {

    private val originalUserDir = System.getProperty("user.dir")

    @AfterEach
    fun tearDown() {
        System.setProperty("user.dir", originalUserDir)
    }

    @Test
    @DisplayName("密码与令牌类路径命中敏感标记")
    fun sensitiveMarkersAreDetected() {
        assertTrue(ServerOpsRedaction.isSensitive("rcon.password"))
        assertTrue(ServerOpsRedaction.isSensitive("database.password"))
        assertTrue(ServerOpsRedaction.isSensitive("settings.secret-key"))
        assertTrue(ServerOpsRedaction.isSensitive("auth.token"))
        assertTrue(ServerOpsRedaction.isSensitive("private-key"))
        assertTrue(ServerOpsRedaction.isSensitive("credentials"))
        assertFalse(ServerOpsRedaction.isSensitive("server.port"))
        assertFalse(ServerOpsRedaction.isSensitive("spawn-protection"))
    }

    @Test
    @DisplayName("脱敏值不泄露原值与长度")
    fun maskDoesNotLeakValueOrLength() {
        assertEquals(ServerOpsRedaction.MASK, ServerOpsRedaction.redact("rcon.password", "x"))
        assertEquals(ServerOpsRedaction.MASK, ServerOpsRedaction.redact("rcon.password", "a-very-long-secret"))
        assertEquals("25565", ServerOpsRedaction.redact("server-port", "25565"))
    }

    @Test
    @DisplayName("config.read 对敏感键返回掩码而非原值")
    fun configReadMasksSensitiveEntries() {
        val directory = Files.createTempDirectory("serverops-redact").toFile()
        System.setProperty("user.dir", directory.absolutePath)
        File(directory, "server.properties").writeText(
            "server-port=25565\nrcon.password=topsecret\n",
            Charsets.UTF_8,
        )

        val entries = ServerOpsConfigStore.read("server.properties").entries.associate { it.path to it.value }

        assertEquals("25565", entries["server-port"])
        assertEquals(ServerOpsRedaction.MASK, entries["rcon.password"])
    }

    @Test
    @DisplayName("config.set 回执不回显写入的敏感值")
    fun configSetReceiptDoesNotEchoSecret() {
        val directory = Files.createTempDirectory("serverops-redact").toFile()
        System.setProperty("user.dir", directory.absolutePath)
        File(directory, "server.properties").writeText("rcon.password=old\n", Charsets.UTF_8)

        val receipt = ServerOpsConfigStore.set("server.properties", "rcon.password", "newsecret", true)

        assertEquals(ServerOpsRedaction.MASK, receipt.value)
        assertTrue(File(directory, "server.properties").readText(Charsets.UTF_8).contains("newsecret"),
            "脱敏只作用于出桥回执，磁盘上必须写入真实值")
    }
}
