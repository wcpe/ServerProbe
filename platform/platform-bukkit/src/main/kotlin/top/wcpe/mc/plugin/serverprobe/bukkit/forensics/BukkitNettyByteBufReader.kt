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

    /**
     * 取证存储关闭期间的轻量读取：只取长度与回退类型判别所需的数个字节前缀。
     *
     * 此时逐包明细不会入队（enqueue 恒 false），摘要/载荷字节纯属被丢弃的计算——
     * 每包一次 SHA-256 全量哈希、64 字符 hex 与至多 maxPayloadBytes 的候选数组分配，
     * 在包洪流下是火焰图实测热点。流量聚合只需要 originalLength 与包类型，
     * 包类型在解码侧配对获得，回退类型只需 VarInt 头部数个字节即可判定。
     */
    fun readLightweight(message: Any, direction: PacketDirection): RawPacketCapture? {
        if (message !is ByteBuf) return null
        val length = message.readableBytes().coerceAtLeast(0)
        // 前缀字节不出本函数作用域（仅用于 VarInt 判别），线程缓冲复用消除逐包 5 字节数组分配。
        val prefix = VARINT_SCRATCH.get()
        val prefixLen = length.coerceAtMost(MAX_VAR_INT_BYTES).coerceAtLeast(0)
        if (prefixLen > 0) message.getBytes(message.readerIndex(), prefix, 0, prefixLen)
        return RawPacketCapture(length, "", EMPTY_PAYLOAD, fallbackType(direction, prefix, prefixLen))
    }

    /** 读取摘要和至多 [maxPayloadBytes] 的前缀；非 ByteBuf 消息返回 null。 */
    fun read(message: Any, direction: PacketDirection, maxPayloadBytes: Int): RawPacketCapture? {
        if (message !is ByteBuf) return null
        val length = message.readableBytes().coerceAtLeast(0)
        val candidate = ByteArray(length.coerceAtMost(maxPayloadBytes.coerceAtLeast(0)))
        val digest = sha256Digest()
        consume(message, length, candidate, digest)
        return RawPacketCapture(length, hex(digest.digest()), candidate, fallbackType(direction, candidate))
    }

    private fun consume(buf: ByteBuf, length: Int, candidate: ByteArray, digest: MessageDigest) {
        val base = buf.readerIndex()
        if (length <= candidate.size) {
            // 快路径（绝大多数包）：一次读进候选缓冲、一趟哈希，零中间数组分配。
            buf.getBytes(base, candidate, 0, length)
            digest.update(candidate, 0, length)
            return
        }
        var offset = 0
        var candidateOffset = 0
        while (offset < length) {
            val chunk = ByteArray((length - offset).coerceAtMost(CHUNK_BYTES))
            buf.getBytes(base + offset, chunk)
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
        fallbackType(direction, candidate, candidate.size)

    private fun fallbackType(direction: PacketDirection, candidate: ByteArray, length: Int): String {
        val id = readVarInt(candidate, length)
        // 回退类型字符串完全由（方向, 包id）决定：小 id 走数组槽 O(1) 无装箱无哈希，
        // 大 id/未知走 CHM；逐包拼接在包洪流下是实测分配热点（JFR 75s 窗口 ~8GB）。
        val slot = id ?: UNKNOWN_ID_KEY
        return if (slot in 0 until SMALL_ID_SLOTS) {
            val slots = FALLBACK_SLOTS[direction.ordinal]
            slots[slot] ?: buildFallbackType(direction, id).also { slots[slot] = it }
        } else {
            val key = (direction.ordinal.toLong() shl 32) or (slot.toLong() and 0xFFFFFFFFL)
            FALLBACK_TYPE_CACHE.getOrPut(key) { buildFallbackType(direction, id) }
        }
    }

    private fun buildFallbackType(direction: PacketDirection, id: Int?): String =
        "bukkit.raw.${direction.name.lowercase()}.${id ?: UNKNOWN_PACKET_ID}"

    private fun readVarInt(bytes: ByteArray): Int? = readVarInt(bytes, bytes.size)

    private fun readVarInt(bytes: ByteArray, length: Int): Int? {
        var result = 0
        val limit = length.coerceAtMost(MAX_VAR_INT_BYTES)
        for (index in 0 until limit) {
            val byte = bytes[index].toInt()
            result = result or ((byte and VALUE_MASK) shl (BITS_PER_BYTE * index))
            if (byte and CONTINUATION_MASK == 0) return result
        }
        return null
    }

    /**
     * 十六进制按位查表一次成型；逐字节 format 会在 EventLoop 上每包产生数十个临时字符串。
     * 摘要定长 32 字节（64 字符），线程缓冲复用消除每包一次 char[] 分配；
     * String 构造拷贝内容，复用缓冲不会洩出可变状态。
     */
    private fun hex(bytes: ByteArray): String {
        val chars = HEX_BUFFER.get()
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            chars[index * 2] = HEX_DIGITS[value ushr 4]
            chars[index * 2 + 1] = HEX_DIGITS[value and 0xF]
        }
        return String(chars, 0, bytes.size * 2)
    }

    /** EventLoop 线程复用 digest 实例（reset 语义）；每包 getInstance 会重复走提供者查找与对象分配。 */
    private fun sha256Digest(): MessageDigest {
        val digest = DIGEST_CACHE.get()
        digest.reset()
        return digest
    }

    private val DIGEST_CACHE: ThreadLocal<MessageDigest> = ThreadLocal.withInitial { MessageDigest.getInstance(SHA_256) }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()
    private val HEX_BUFFER: ThreadLocal<CharArray> = ThreadLocal.withInitial { CharArray(SHA256_HEX_CHARS) }
    private const val SHA256_HEX_CHARS = 64
    private const val SHA_256 = "SHA-256"
    private const val CHUNK_BYTES = 8 * 1_024
    private const val MAX_VAR_INT_BYTES = 5
    private const val BITS_PER_BYTE = 7
    private const val VALUE_MASK = 0x7F
    private const val CONTINUATION_MASK = 0x80
    private const val UNKNOWN_PACKET_ID = "unknown"
    private const val UNKNOWN_ID_KEY = -1
    private const val SMALL_ID_SLOTS = 4096
    private val FALLBACK_SLOTS = Array(PacketDirection.values().size) { arrayOfNulls<String>(SMALL_ID_SLOTS) }
    private val FALLBACK_TYPE_CACHE = java.util.concurrent.ConcurrentHashMap<Long, String>()
    private val VARINT_SCRATCH: ThreadLocal<ByteArray> = ThreadLocal.withInitial { ByteArray(MAX_VAR_INT_BYTES) }
    private val EMPTY_PAYLOAD = ByteArray(0)
}
