package top.wcpe.mc.plugin.serverprobe.velocity.forensics

import io.netty.buffer.ByteBuf
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyByteBufReader
import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyRawPacketCapture
import java.security.MessageDigest

/**
 * Velocity 端的字节读取器：**直连 Netty `ByteBuf`**，零反射。
 *
 * 取证是每个数据包都要走的路径，而代理端承载全部玩家流量——同样的固定开销在这里
 * 被在线人数线性放大。本模块已 `compileOnly` Netty，可直接静态派发。
 *
 * 产出语义与 core 的 `ReflectiveNettyByteBufReader` 完全一致。
 */
internal object VelocityByteBufReader : NettyByteBufReader {

    private const val SHA_256 = "SHA-256"
    private const val CHUNK_BYTES = 8 * 1_024
    private const val MAX_VAR_INT_BYTES = 5
    private const val BITS_PER_BYTE = 7
    private const val VALUE_MASK = 0x7F
    private const val CONTINUATION_MASK = 0x80
    private const val UNKNOWN_PACKET_ID = "unknown"

    private val digestHolder = ThreadLocal<MessageDigest?>()
    private val chunkHolder = ThreadLocal<ByteArray?>()

    override fun read(
        message: Any,
        platformId: String,
        direction: PacketDirection,
        maxPayloadBytes: Int,
    ): NettyRawPacketCapture? {
        val buffer = message as? ByteBuf ?: return null
        val length = buffer.readableBytes().coerceAtLeast(0)
        val candidate = ByteArray(length.coerceAtMost(maxPayloadBytes.coerceAtLeast(0)))
        val digest = digestOfCurrentThread()
        val chunk = reusableChunk()
        val readerIndex = buffer.readerIndex()
        var offset = 0
        var candidateOffset = 0
        while (offset < length) {
            val size = (length - offset).coerceAtMost(CHUNK_BYTES)
            buffer.getBytes(readerIndex + offset, chunk, 0, size)
            digest.update(chunk, 0, size)
            val copied = (candidate.size - candidateOffset).coerceAtLeast(0).coerceAtMost(size)
            if (copied > 0) System.arraycopy(chunk, 0, candidate, candidateOffset, copied)
            candidateOffset += copied
            offset += size
        }
        val packetId = readVarInt(candidate) ?: UNKNOWN_PACKET_ID
        return NettyRawPacketCapture(length, hex(digest.digest()), candidate, "$platformId.raw.${direction.name.lowercase()}.$packetId")
    }

    private fun digestOfCurrentThread(): MessageDigest =
        digestHolder.get() ?: MessageDigest.getInstance(SHA_256).also(digestHolder::set)

    private fun reusableChunk(): ByteArray =
        chunkHolder.get() ?: ByteArray(CHUNK_BYTES).also(chunkHolder::set)

    private fun readVarInt(bytes: ByteArray): Int? {
        var result = 0
        bytes.take(MAX_VAR_INT_BYTES).forEachIndexed { index, byte ->
            result = result or ((byte.toInt() and VALUE_MASK) shl (BITS_PER_BYTE * index))
            if (byte.toInt() and CONTINUATION_MASK == 0) return result
        }
        return null
    }

    private fun hex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            out[index * 2] = HEX_DIGITS[value ushr 4]
            out[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return String(out)
    }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
}
