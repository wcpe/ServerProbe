package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.buffer.ByteBuf
import io.netty.buffer.UnpooledByteBufAllocator
import io.netty.buffer.UnpooledHeapByteBuf
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.security.MessageDigest

/** 直接观察真实缓冲区的读取目标，避免依赖运行环境的分配量阈值。 */
class BukkitNettyByteBufReaderTest {

    @Test
    fun `跨块读取复用线程中转数组且不会污染短尾块和上次前缀`() {
        val buffer = TrackingBuffer()
        try {
            val first = read(buffer, 24_594, 16_384)
            val prefix = first.candidatePayload.copyOf()
            val second = read(buffer, 16_385, 16_383)
            assertNotSame(first.candidatePayload, second.candidatePayload)
            assertArrayEquals(prefix, first.candidatePayload)
            assertEquals(listOf(8192, 8192, 8192, 18, 8192, 8192, 1), buffer.lengths)
            assertEquals(1, buffer.targets.size)
            assertNotSame(first.candidatePayload, buffer.targets.single())
        } finally {
            buffer.release()
        }
    }

    @Test
    fun `候选阈值内直接读取且轻量模式只读取头部`() {
        val buffer = TrackingBuffer()
        try {
            val capture = read(buffer, 16_384, 16_384)
            assertSame(capture.candidatePayload, buffer.targets.single())
            val light = checkNotNull(BukkitNettyByteBufReader.readLightweight(buffer, PacketDirection.INGRESS))
            assertEquals(capture.fallbackPacketType, light.fallbackPacketType)
            assertEquals("", light.sha256)
            // 当前包号为零，轻量读取只访问绝对下标 1，不应复制其后的四个字节。
            assertEquals(listOf(1), buffer.firstByteIndices)
            assertEquals(listOf(16_384), buffer.lengths)
            assertEquals(1, buffer.readerIndex())
            assertSame(capture.candidatePayload, buffer.targets.single())

            // 多字节包号从第二字节起补齐前缀，整个读取仍以五个字节为上限。
            buffer.setByte(1, 0xAC).setByte(2, 2)
            val multi = checkNotNull(BukkitNettyByteBufReader.readLightweight(buffer, PacketDirection.INGRESS))
            assertEquals("bukkit.raw.ingress.300", multi.fallbackPacketType)
            assertEquals(listOf(1, 1), buffer.firstByteIndices)
            assertEquals(listOf(16_384, 4), buffer.lengths)
            assertEquals(1, buffer.readerIndex())
            assertEquals(1, buffer.refCnt())
        } finally {
            buffer.release()
        }
    }

    @Test
    fun `范围外包类型会被替换且负数包号不混入未知槽`() {
        val buffer = TrackingBuffer()
        try {
            fun type(vararg bytes: Int): String {
                buffer.clear()
                bytes.forEach { buffer.writeByte(it) }
                return checkNotNull(BukkitNettyByteBufReader.readLightweight(buffer, PacketDirection.INGRESS)).fallbackPacketType
            }
            val first = type(0x88, 0x27)
            assertEquals("bukkit.raw.ingress.5000", first)
            assertSame(first, type(0x88, 0x27))
            repeat(4096) { index ->
                val id = index + 5001
                type((id and 127) or 128, id ushr 7)
            }
            assertNotSame(first, type(0x88, 0x27))
            assertEquals("bukkit.raw.ingress.unknown", type(0x80))
            assertEquals("bukkit.raw.ingress.-1", type(255, 255, 255, 255, 15))
        } finally {
            buffer.release()
        }
    }

    private fun read(buffer: TrackingBuffer, length: Int, limit: Int): RawPacketCapture {
        val bytes = ByteArray(length) { (it + length).toByte() }
        buffer.clear().writeByte(7).writeBytes(bytes).readerIndex(1)
        val capture = checkNotNull(BukkitNettyByteBufReader.read(buffer, PacketDirection.INGRESS, limit))
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(digest, capture.sha256)
        assertEquals(length, capture.originalLength)
        assertArrayEquals(bytes.copyOf(limit), capture.candidatePayload)
        assertEquals(1, buffer.readerIndex())
        assertEquals(1, buffer.refCnt())
        return capture
    }

    private class TrackingBuffer : UnpooledHeapByteBuf(UnpooledByteBufAllocator.DEFAULT, 32_768, 32_768) {
        val targets = mutableSetOf<ByteArray>()
        val lengths = mutableListOf<Int>()
        val firstByteIndices = mutableListOf<Int>()

        override fun getUnsignedByte(index: Int): Short {
            firstByteIndices += index
            return super.getUnsignedByte(index)
        }

        override fun getBytes(index: Int, dst: ByteArray, dstIndex: Int, length: Int): ByteBuf {
            targets += dst
            lengths += length
            return super.getBytes(index, dst, dstIndex, length)
        }
    }
}
