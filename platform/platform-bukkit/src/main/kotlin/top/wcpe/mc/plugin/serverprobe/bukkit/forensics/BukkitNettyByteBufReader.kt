package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.buffer.ByteBuf
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.security.MessageDigest

/**
 * 分块读取服务端 Netty ByteBuf，不把 ByteBuf 或整包移出 EventLoop。
 *
 * 本模块编译期 `compileOnly` 引用 netty-buffer（运行期由服务端自带），
 * `readableBytes/readerIndex/getBytes(int, byte[])` 签名自 Netty 4.0 起未变，
 * 直接静态调用;此前的反射分派属编译期可见 API 的误用,且每包三次全方法表扫描无缓存。
 */
internal object BukkitNettyByteBufReader {

    /** 读取摘要和至多 [maxPayloadBytes] 的前缀；非 ByteBuf 消息返回 null。 */
    fun read(message: Any, direction: PacketDirection, maxPayloadBytes: Int): RawPacketCapture? {
        if (message !is ByteBuf) return null
        val length = message.readableBytes().coerceAtLeast(0)
        val candidate = ByteArray(length.coerceAtMost(maxPayloadBytes.coerceAtLeast(0)))
        val digest = MessageDigest.getInstance(SHA_256)
        consume(message, length, candidate, digest)
        return RawPacketCapture(length, hex(digest.digest()), candidate, fallbackType(direction, candidate))
    }

    private fun consume(buf: ByteBuf, length: Int, candidate: ByteArray, digest: MessageDigest) {
        var offset = 0
        var candidateOffset = 0
        while (offset < length) {
            val chunk = ByteArray((length - offset).coerceAtMost(CHUNK_BYTES))
            buf.getBytes(buf.readerIndex() + offset, chunk)
            digest.update(chunk)
            candidateOffset += copyCandidate(chunk, candidate, candidateOffset)
            offset += chunk.size
        }
    }

    private fun copyCandidate(chunk: ByteArray, candidate: ByteArray, offset: Int): Int {
        val copied = (candidate.size - offset).coerceAtLeast(0).coerceAtMost(chunk.size)
        if (copied > 0) System.arraycopy(chunk, 0, candidate, offset, copied)
        return copied
    }

    private fun fallbackType(direction: PacketDirection, candidate: ByteArray): String =
        "bukkit.raw.${direction.name.lowercase()}.${readVarInt(candidate) ?: UNKNOWN_PACKET_ID}"

    private fun readVarInt(bytes: ByteArray): Int? {
        var result = 0
        bytes.take(MAX_VAR_INT_BYTES).forEachIndexed { index, byte ->
            result = result or ((byte.toInt() and VALUE_MASK) shl (BITS_PER_BYTE * index))
            if (byte.toInt() and CONTINUATION_MASK == 0) return result
        }
        return null
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private const val SHA_256 = "SHA-256"
    private const val CHUNK_BYTES = 8 * 1_024
    private const val MAX_VAR_INT_BYTES = 5
    private const val BITS_PER_BYTE = 7
    private const val VALUE_MASK = 0x7F
    private const val CONTINUATION_MASK = 0x80
    private const val UNKNOWN_PACKET_ID = "unknown"
}
