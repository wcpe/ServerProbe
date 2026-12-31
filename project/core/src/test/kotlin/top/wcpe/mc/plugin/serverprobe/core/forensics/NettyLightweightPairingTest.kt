package top.wcpe.mc.plugin.serverprobe.core.forensics

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection.EGRESS
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection.INGRESS

class NettyLightweightPairingTest {
    private val traffic = PacketTrafficAggregator()
    private val details = mutableListOf<PacketForensicsObservation>()
    private var active = false
    private val reader = CountingReader()
    private val pairing = NettyPacketPairing(
        NettyPacketIdentity(null, null, "203.0.113.77"),
        "bungee",
        NettyPacketForensicsRecorder(
            details::add,
            traffic,
            PacketCapturePolicy(setOf("bungee.PluginMessage"), setOf("probe:yes"), 64),
            detailCaptureActive = { active },
        ),
        payloadCaptureActive = { active },
    ).apply { decodedHandlerAvailable = true }

    @Test
    fun `单字节包号只取首字节且不移动读指针`() {
        val buffer = Unpooled.wrappedBuffer(byteArrayOf(9, 127, 5, 3, 2, 1)).readerIndex(1)
        try {
            pairing.decodedHandlerAvailable = false
            reader.recordLightweight(buffer, INGRESS, pairing)
            assertEquals(1, reader.bytesRead)
            assertEquals(1, buffer.readerIndex())
            val report = traffic.snapshotAndReset(1000)
            assertEquals(mapOf("bungee.raw.ingress.127" to 1L), report.packetTypeCounts)
            assertEquals(5L, report.ingressBytesPerSecond)
        } finally {
            buffer.release()
        }
    }

    @Test
    fun `已解码出站只取长度，未配对时从当前位置解析包号且不消耗字节`() {
        val buf = Unpooled.wrappedBuffer(byteArrayOf(99, 0xac.toByte(), 2, 3)).readerIndex(1)
        try {
            pairing.onOutboundPacket(PacketWrapper(PlainPacket()))
            reader.recordLightweight("非字节消息", EGRESS, pairing)
            reader.recordLightweight(buf, EGRESS, pairing)
            assertEquals(0, reader.bytesRead)
            reader.recordLightweight(buf, EGRESS, pairing)
            assertEquals(3, reader.bytesRead)
            assertEquals(1, buf.readerIndex())
            assertEquals(1, buf.refCnt())
        } finally {
            buf.release()
        }
        val report = traffic.snapshotAndReset(1000)
        assertEquals(mapOf("bungee.PacketWrapper" to 1L, "bungee.raw.egress.300" to 1L), report.packetTypeCounts)
        assertEquals(6L, report.egressBytesPerSecond)
        assertEquals(2L, report.maskedIpPacketCounts.values.sum())
        assertTrue(details.isEmpty())
    }

    @Test
    fun `轻量与完整入站共用配对顺序，溢出断连和热切换只结算一次`() {
        repeat(96) { id ->
            val buf = Unpooled.wrappedBuffer(byteArrayOf(id.toByte(), 7))
            try {
                reader.recordLightweight(buf, INGRESS, pairing)
            } finally {
                buf.release()
            }
        }
        active = true
        val full = NettyRawPacketCapture(3, "hash", byteArrayOf(1, 2, 3), "full")
        pairing.onInboundRaw(full)
        val disabled = PluginMessage("probe:yes")
        repeat(31) { pairing.onInboundPacket(PacketWrapper(disabled)) }
        assertEquals(0, disabled.reads)
        assertTrue(details.isEmpty())
        pairing.onInboundPacket(PacketWrapper(PluginMessage("probe:yes")))
        active = false
        pairing.recordLightweight(INGRESS, 5, null)
        pairing.onOutboundPacket(PacketWrapper(disabled))
        active = true
        pairing.onOutboundRaw(full)
        pairing.onInboundRaw(full)
        pairing.flush()
        pairing.flush()
        pairing.onInboundPacket(PlainPacket())
        val report = traffic.snapshotAndReset(1000)
        val expected = (0..64).associate { "bungee.raw.ingress.$it" to 1L } +
            mapOf("bungee.PluginMessage" to 33L, "bungee.raw.ingress.unknown" to 1L, "full" to 1L)
        assertEquals(expected, report.packetTypeCounts)
        assertEquals(203L, report.ingressBytesPerSecond)
        assertEquals(3L, report.egressBytesPerSecond)
        assertEquals(listOf("probe:yes", null), details.map { it.channel })
        assertEquals(0, disabled.reads)
    }

    @Test
    fun `解码处理器缺失时空包及截断包均立即回退且无补录`() {
        pairing.decodedHandlerAvailable = false
        for (bytes in listOf(byteArrayOf(), byteArrayOf(0x80.toByte()))) {
            val buf = Unpooled.wrappedBuffer(bytes)
            try {
                reader.recordLightweight(buf, INGRESS, pairing)
            } finally {
                buf.release()
            }
        }
        assertEquals(mapOf("bungee.raw.ingress.unknown" to 2L), traffic.snapshotAndReset(1000).packetTypeCounts)
        active = true
        pairing.flush()
        assertTrue(details.isEmpty())
    }

    class PacketWrapper(@JvmField val packet: Any)
    class PlainPacket
    class PluginMessage(private val tag: String) {
        var reads = 0
        fun getTag(): String {
            reads++
            return tag
        }
    }

    private class CountingReader : DirectNettyByteBufReader() {
        var bytesRead = 0
        override fun byteBufOf(message: Any): Any? = message as? ByteBuf
        override fun readableBytesOf(buffer: Any): Int = (buffer as ByteBuf).readableBytes()
        override fun readerIndexOf(buffer: Any): Int = (buffer as ByteBuf).readerIndex()
        override fun firstByteOf(buffer: Any, index: Int): Int {
            bytesRead++
            return (buffer as ByteBuf).getUnsignedByte(index).toInt()
        }
        override fun getBytesOf(buffer: Any, index: Int, dst: ByteArray, dstIndex: Int, length: Int) {
            bytesRead += length
            (buffer as ByteBuf).getBytes(index, dst, dstIndex, length)
        }
    }
}
