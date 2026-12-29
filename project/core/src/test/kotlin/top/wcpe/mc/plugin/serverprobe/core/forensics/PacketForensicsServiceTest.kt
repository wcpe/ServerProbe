package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration
import java.nio.file.Path

/** 运行期取证开关与历史只读查询测试。 */
class PacketForensicsServiceTest {

    @Test
    @DisplayName("关闭采集后仍可查询刚抓到的历史记录")
    fun capturedRecordsRemainQueryableAfterDisable(@TempDir directory: Path) {
        val service = PacketForensicsService(
            databasePathOverride = directory.resolve("packets.db"),
            retentionDaysOverride = 7,
            maxDatabaseBytesOverride = 16L * 1_024L * 1_024L,
        )
        try {
            val now = System.currentTimeMillis()
            assertTrue(awaitEnabled(service), service.status().unavailableReason)
            assertTrue(service.enqueue(observation(now - 2)), "开启后应接收写入")
            assertTrue(service.enqueue(observation(now - 1)), "开启后应接收写入")

            service.disable()
            service.disable()
            assertFalse(service.isActive())
            assertFalse(service.enqueue(observation(now)), "关闭后不得继续采集")

            val page = service.query(NetworkPacketQuery.builder().sinceMs(now - 10).untilMs(now + 10).limit(100).build())
            assertEquals(listOf(now - 1, now - 2), page.records.map { it.capturedAtMs })
        } finally {
            service.stop()
        }
    }

    @Test
    @DisplayName("关闭后可重新开启并继续追加记录")
    fun captureCanResumeAfterDisable(@TempDir directory: Path) {
        val service = PacketForensicsService(
            databasePathOverride = directory.resolve("packets.db"),
            retentionDaysOverride = 7,
            maxDatabaseBytesOverride = 16L * 1_024L * 1_024L,
        )
        try {
            val now = System.currentTimeMillis()
            assertTrue(awaitEnabled(service))
            assertTrue(service.enqueue(observation(now - 2)))
            service.disable()

            assertTrue(awaitEnabled(service), "关闭后应能重新开启")
            assertTrue(service.enqueue(observation(now - 1)))
            service.disable()

            val page = service.query(NetworkPacketQuery.builder().sinceMs(now - 10).untilMs(now + 10).limit(100).build())
            assertEquals(listOf(now - 1, now - 2), page.records.map { it.capturedAtMs })
        } finally {
            service.stop()
        }
    }

    @Test
    @DisplayName("默认关闭重启后仍可查询历史记录")
    fun historyRemainQueryableAfterRestartWithDefaultDisabled(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        val now = System.currentTimeMillis()
        val first = PacketForensicsService(db, 7, 16L * 1_024L * 1_024L)
        try {
            assertTrue(awaitEnabled(first))
            assertTrue(first.enqueue(observation(now - 1)))
            first.disable()
        } finally {
            first.stop()
        }

        val restarted = PacketForensicsService(db, 7, 16L * 1_024L * 1_024L)
        try {
            ProbeConfig.conf = testConfiguration(mapOf("network-forensics.enabled" to false))
            restarted.start()
            assertFalse(restarted.isActive(), "默认关闭重启后不应恢复采集")
            val page = restarted.query(NetworkPacketQuery.builder().sinceMs(now - 10).untilMs(now + 10).limit(100).build())
            assertEquals(listOf(now - 1), page.records.map { it.capturedAtMs })
        } finally {
            restarted.stop()
        }
    }

    @Test
    @DisplayName("停止采集后过期记录仍会被清理")
    fun expiredRecordsArePrunedAfterCaptureDisabled(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        val now = System.currentTimeMillis()
        val expired = now - 8L * 24L * 60L * 60L * 1000L
        val first = PacketForensicsService(db, 30, 16L * 1_024L * 1_024L)
        try {
            assertTrue(awaitEnabled(first))
            assertTrue(first.enqueue(observation(expired)))
            assertTrue(first.enqueue(observation(now)))
            first.disable()
            val stored = first.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now + 1).limit(100).build())
            assertEquals(listOf(now, expired), stored.records.map { it.capturedAtMs })
        } finally {
            first.stop()
        }

        val restarted = PacketForensicsService(db, 7, 16L * 1_024L * 1_024L)
        try {
            ProbeConfig.conf = testConfiguration(mapOf("network-forensics.enabled" to false))
            restarted.start()
            assertTrue(restarted.awaitStorageReady(30_000), "首次只读维护未完成")
            val remaining = restarted.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now + 1).limit(100).build())
            assertEquals(listOf(now), remaining.records.map { it.capturedAtMs }, "只删除已过期记录")
            assertFalse(restarted.isActive())
        } finally {
            restarted.stop()
        }
    }

    @Test
    @DisplayName("默认关闭启动后重新开启仍会补齐存量库迁移")
    fun reenableAfterReadOnlyStartupCompletesPendingMigration(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE seed(value TEXT)")
                statement.execute("INSERT INTO seed VALUES ('x')")
            }
        }
        val service = PacketForensicsService(db, 7, 16L * 1_024L * 1_024L)
        try {
            ProbeConfig.conf = testConfiguration(mapOf("network-forensics.enabled" to false))
            service.start()
            assertFalse(service.isActive())
            assertTrue(awaitEnabled(service), service.status().unavailableReason)
            assertEquals(2, queryAutoVacuum(db), "重新开启后应补齐 incremental auto-vacuum 迁移")
        } finally {
            service.stop()
        }
    }

    @Test
    fun `配置热切换复用存储并保留手动开关 无关重载不能重新开启`(@TempDir directory: Path) {
        val service = PacketForensicsService(directory.resolve("packets.db"), 7, 16L * 1_024L * 1_024L)
        val settings = mutableMapOf<String, Any>("network-forensics.enabled" to false)
        ProbeConfig.conf = testConfiguration(settings)
        try {
            service.start()
            assertFalse(service.isActive())
            assertTrue(awaitEnabled(service))
            RuntimeConfigHooks.refresh()
            assertTrue(service.isActive())
            settings["network-forensics.enabled"] = true
            RuntimeConfigHooks.refresh()
            service.disable()
            RuntimeConfigHooks.refresh()
            assertFalse(service.isActive())
            settings["network-forensics.enabled"] = false
            RuntimeConfigHooks.refresh()
            settings["network-forensics.enabled"] = true
            RuntimeConfigHooks.refresh()
            assertTrue(service.awaitStorageReady(30_000))
            settings["network-forensics.enabled"] = false
            RuntimeConfigHooks.refresh()
            assertFalse(service.isActive())
        } finally {
            service.stop()
        }
        settings["network-forensics.enabled"] = true
        RuntimeConfigHooks.refresh()
        assertFalse(service.isActive())
    }

    @Test
    fun `已连接的记录器跟随载荷上限与双白名单热更 配置关闭后历史仍可查`(@TempDir directory: Path) {
        val service = PacketForensicsService(directory.resolve("packets.db"), 7, 16L * 1_024L * 1_024L)
        val settings = mutableMapOf<String, Any>(
            "network-forensics.enabled" to true,
            "network-forensics.max-payload-bytes" to 2,
            "network-forensics.payload-packet-types" to listOf("bungee.PluginMessage"),
            "network-forensics.payload-channels" to listOf("probe:test"),
        )
        ProbeConfig.conf = testConfiguration(settings)
        val recorder = service.recorder(PacketTrafficAggregator())
        fun write() {
            recorder.record(
                NettyPacketIdentity(null, null, null), PacketDirection.INGRESS, "bungee.PluginMessage", "probe:test",
                NettyRawPacketCapture(4, "hash", byteArrayOf(1, 2, 3, 4), "raw"),
            )
        }
        try {
            service.start()
            assertTrue(service.awaitStorageReady(30_000))
            assertEquals(2, recorder.maxPayloadBytes)
            write()
            settings["network-forensics.max-payload-bytes"] = 4
            assertEquals(2, recorder.maxPayloadBytes, "Netty 读取已发布快照，不逐包读配置")
            service.reconfigure()
            assertEquals(4, recorder.maxPayloadBytes)
            write()
            settings["network-forensics.payload-channels"] = emptyList<String>()
            service.reconfigure()
            write()
            settings["network-forensics.payload-channels"] = listOf("probe:test")
            settings["network-forensics.payload-packet-types"] = emptyList<String>()
            service.reconfigure()
            write()
            settings["network-forensics.enabled"] = false
            service.reconfigure()
            write()
            val query = NetworkPacketQuery.builder().sinceMs(0).untilMs(System.currentTimeMillis() + 1).limit(100).build()
            val rows = service.query(query).records.sortedBy { it.id }
            assertEquals(listOf("AQI=", "AQIDBA==", null, null), rows.map { it.payloadBase64 })
        } finally {
            service.stop()
        }
    }

    private fun queryAutoVacuum(db: Path): Int =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA auto_vacuum").use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }

    /** 大库迁移可能超过命令的短确认窗口，继续等同一次启动的结果。 */
    private fun awaitEnabled(service: PacketForensicsService): Boolean =
        service.enable().available || service.awaitStorageReady(30_000)

    private fun observation(capturedAtMs: Long): PacketForensicsObservation {
        val payload = ByteArray(8) { 'a'.code.toByte() }
        return PacketForensicsObservation(
            capturedAtMs = capturedAtMs,
            direction = PacketDirection.INGRESS,
            playerUuid = "00000000-0000-0000-0000-000000000001",
            playerName = "Probe",
            ip = "203.0.113.7",
            packetType = "LoginPayload",
            channel = null,
            payload = PacketCapturePolicy(setOf("LoginPayload"), emptySet(), payload.size)
                .capture("LoginPayload", null, payload),
        )
    }
}
