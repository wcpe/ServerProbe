package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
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
            val enabled = service.enable()
            assertTrue(enabled.available, enabled.unavailableReason)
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
            assertTrue(service.enable().available)
            assertTrue(service.enqueue(observation(now - 2)))
            service.disable()

            assertTrue(service.enable().available, "关闭后应能重新开启")
            assertTrue(service.enqueue(observation(now - 1)))
            service.disable()

            val page = service.query(NetworkPacketQuery.builder().sinceMs(now - 10).untilMs(now + 10).limit(100).build())
            assertEquals(listOf(now - 1, now - 2), page.records.map { it.capturedAtMs })
        } finally {
            service.stop()
        }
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
