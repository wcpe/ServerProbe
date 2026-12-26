package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.core.forensics.PacketCapturePolicy
import top.wcpe.mc.plugin.serverprobe.core.forensics.PacketForensicsObservation
import top.wcpe.mc.plugin.serverprobe.core.forensics.PacketTrafficAggregator

/** Netty EventLoop 写入器的无 Bukkit 依赖测试。 */
class BukkitPacketForensicsRecorderTest {

    /** 写入器应同时更新聚合和有界取证记录。 */
    @Test
    @DisplayName("记录包时更新双向聚合与取证队列")
    fun recordsTrafficAndForensics() {
        val records = ArrayList<PacketForensicsObservation>()
        val aggregator = PacketTrafficAggregator()
        val recorder = BukkitPacketForensicsRecorder(
            enqueue = { records += it; true },
            aggregator = aggregator,
            capturePolicy = PacketCapturePolicy(setOf("bukkit.PluginMessage"), setOf("probe:test"), 64),
            nowMs = { 123L },
        )

        recorder.record(
            BukkitPacketIdentity("uuid", "玩家", "203.0.113.7"),
            PacketDirection.INGRESS,
            "bukkit.PluginMessage",
            "probe:test",
            RawPacketCapture(5, "hash", byteArrayOf(1, 2, 3), "bukkit.raw.ingress.1"),
        )

        assertEquals(1, records.size)
        assertEquals("玩家", records.single().playerName)
        assertTrue(records.single().payload.payloadBase64 != null)
        assertEquals(1, aggregator.snapshotAndReset(1_000).ingressPacketsPerSecond)
    }

    /** 无法解析频道的 Plugin Message 不得绕过双白名单。 */
    @Test
    @DisplayName("未解析插件频道不保存完整载荷")
    fun rejectsUnresolvedPluginChannelPayload() {
        val records = ArrayList<PacketForensicsObservation>()
        val pairing = BukkitPacketPairing(
            BukkitPacketIdentity(null, null, null),
            BukkitPacketForensicsRecorder(
                enqueue = { records += it; true },
                aggregator = PacketTrafficAggregator(),
                capturePolicy = PacketCapturePolicy(setOf("bukkit.ServerboundCustomPayloadPacket"), setOf("probe:test"), 64),
            ),
        ).apply { decodedHandlerAvailable = true }

        pairing.onInboundRaw(RawPacketCapture(1, "hash", byteArrayOf(1), "bukkit.raw.ingress.1"))
        pairing.onInboundPacket(ServerboundCustomPayloadPacket())

        assertEquals(1, records.size)
        assertNull(records.single().payload.payloadBase64)
    }

    @Test
    fun `关闭跳过双向频道且开启后不能补录旧包或空摘要`() {
        var active = false
        val traffic = PacketTrafficAggregator()
        val records = mutableListOf<PacketForensicsObservation>()
        val recorder = BukkitPacketForensicsRecorder(
            enqueue = records::add,
            aggregator = traffic,
            capturePolicy = PacketCapturePolicy(setOf("bukkit.PluginMessage"), setOf("probe:yes"), 64),
            detailCaptureActive = { active },
        )
        val pairing = BukkitPacketPairing(BukkitPacketIdentity(null, null, "203.0.113.1"), recorder)
        pairing.decodedHandlerAvailable = true
        val full = RawPacketCapture(2, "hash", byteArrayOf(1, 2), "fallback")
        val light = full.copy(sha256 = "", candidatePayload = byteArrayOf())
        val packet = PluginMessage("probe:yes")
        pairing.onInboundRaw(full)
        pairing.onInboundPacket(packet)
        pairing.onOutboundPacket(packet)
        pairing.onInboundRaw(light)
        active = true
        pairing.onOutboundRaw(full)
        pairing.onInboundPacket(packet)
        repeat(33) { pairing.onInboundRaw(light) }
        pairing.flush()
        assertEquals(0, packet.reads)
        assertTrue(records.isEmpty())
        pairing.onOutboundPacket(packet)
        pairing.onOutboundRaw(full)
        pairing.onInboundRaw(full)
        pairing.onInboundPacket(PluginMessage("probe:no"))
        assertEquals(listOf("probe:yes", "probe:no"), records.map { it.channel })
        assertTrue(records.first().payload.payloadBase64 != null)
        assertNull(records.last().payload.payloadBase64)
        val report = traffic.snapshotAndReset(1_000)
        assertEquals(mapOf("bukkit.PluginMessage" to 5L, "fallback" to 33L), report.packetTypeCounts)
        assertEquals(72, report.ingressBytesPerSecond)
        assertEquals(4, report.egressBytesPerSecond)
        assertEquals(mapOf("203.0.113.0/24" to 38L), report.maskedIpPacketCounts)
    }

    class PluginMessage(private val value: String) {
        var reads = 0

        fun getChannel(): String {
            reads++
            return value
        }
    }

    private class ServerboundCustomPayloadPacket
}
