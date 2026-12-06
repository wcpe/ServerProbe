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
            first.disable()
        } finally {
            first.stop()
        }

        val restarted = PacketForensicsService(db, 7, 16L * 1_024L * 1_024L)
        try {
            ProbeConfig.conf = testConfiguration(mapOf("network-forensics.enabled" to false))
            restarted.start()
            val deadline = System.nanoTime() + 5_000_000_000L
            var count = -1
            while (System.nanoTime() < deadline) {
                count = restarted.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now).limit(100).build()).records.size
                if (count == 0) break
                Thread.sleep(50)
            }
            assertEquals(0, count, "只读维护线程仍应删除超过保留期的敏感取证记录")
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

    private fun queryAutoVacuum(db: Path): Int =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA auto_vacuum").use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }

    /**
     * 轮询等待取证服务就绪。
     *
     * `enable()` 内部只确认 2 秒窗口（`READY_CONFIRM_TIMEOUT_MILLIS`）；存量大库迁移或磁盘繁忙时
     * 整理会超过该窗口，此时 `enable()` 如实返回 preparing——这是设计行为，不是失败。测试需要给足
     * 预算并轮询，否则在 CI/机械盘上会假红。
     */
    private fun awaitEnabled(
        service: PacketForensicsService,
        timeoutMillis: Long = 30_000,
    ): Boolean {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var ready = service.enable().available
        while (!ready && System.nanoTime() < deadline) {
            Thread.sleep(50)
            ready = service.enable().available
        }
        return ready
    }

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
