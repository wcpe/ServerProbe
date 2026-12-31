package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 直连 Netty `ByteBuf` 的读取器模板：摘要、分块、VarInt 包 ID 与十六进制转换等公共逻辑在此共享。
 *
 * `project:core` 是平台无关模块，不能 `compileOnly` Netty；各平台模块（`platform-bungee` /
 * `platform-velocity`）继承本类，只提供针对自己 `ByteBuf` 的访问点拨口——这样多个平台的
 * 直连实现只有一份，不会各自漂移。
 *
 * 产出语义与 `ReflectiveNettyByteBufReader` 完全一致。
 */
abstract class DirectNettyByteBufReader : NettyByteBufReader {

    final override fun read(
        message: Any,
        platformId: String,
        direction: PacketDirection,
        maxPayloadBytes: Int,
    ): NettyRawPacketCapture? {
        val buffer = byteBufOf(message) ?: return null
        val length = readableBytesOf(buffer).coerceAtLeast(0)
        val candidate = ByteArray(length.coerceAtMost(maxPayloadBytes.coerceAtLeast(0)))
        val digest = digestOfCurrentThread()
        val readerIndex = readerIndexOf(buffer)
        val packetId = if (length <= candidate.size) {
            // 快路径（绝大多数包）：一次读进候选缓冲、一趟哈希，零中间数组分配。
            getBytesOf(buffer, readerIndex, candidate, 0, length)
            digest.update(candidate, 0, length)
            readVarInt(candidate, length)
        } else {
            copyChunked(buffer, readerIndex, length, candidate, digest)
        }
        return NettyRawPacketCapture(
            length,
            hex(digest.digest()),
            candidate,
            NettyFallbackPacketTypes.of(platformId, direction, packetId),
        )
    }

    /**
     * 取证存储关闭期间的轻量读取：只取长度与 VarInt 头部判别的数个前缀字节。
     *
     * 关闭时逐包明细不会入队，摘要 / hex / 候选载荷数组纯属被丢弃的计算。前缀字节不出
     * 本函数作用域，线程缓冲复用消除逐包 5 字节数组分配；长度与回退类型与 [read] 一致。
     */
    final override fun readLightweight(
        message: Any,
        platformId: String,
        direction: PacketDirection,
    ): NettyRawPacketCapture? {
        val buffer = byteBufOf(message) ?: return null
        val length = readableBytesOf(buffer).coerceAtLeast(0)
        return NettyRawPacketCapture(
            originalLength = length,
            sha256 = "",
            candidatePayload = EMPTY_PAYLOAD,
            fallbackPacketType = NettyFallbackPacketTypes.of(platformId, direction, packetIdOf(buffer, length)),
        )
    }

    /** 关闭存储时直送连接的配对队列。已有解码类型的出站包只读取长度。 */
    fun recordLightweight(message: Any, direction: PacketDirection, pairing: NettyPacketPairing) {
        val buffer = byteBufOf(message) ?: return
        val length = readableBytesOf(buffer).coerceAtLeast(0)
        if (direction == PacketDirection.EGRESS && pairing.recordDecodedOutbound(length)) return
        pairing.recordLightweight(direction, length, packetIdOf(buffer, length))
    }

    private fun packetIdOf(buffer: Any, length: Int): Int? {
        if (length == 0) return null
        val index = readerIndexOf(buffer)
        val first = firstByteOf(buffer, index)
        if (first in 0..VALUE_MASK) return first
        val prefix = varIntScratch()
        val prefixLen = length.coerceAtMost(MAX_VAR_INT_BYTES)
        if (first < 0) {
            getBytesOf(buffer, index, prefix, 0, prefixLen)
        } else {
            prefix[0] = first.toByte()
            if (prefixLen > 1) getBytesOf(buffer, index + 1, prefix, 1, prefixLen - 1)
        }
        return readVarInt(prefix, prefixLen)
    }

    /** 超过候选上限的长包走分块路径：复用线程缓冲中转，候选只保留前缀。 */
    private fun copyChunked(buffer: Any, readerIndex: Int, length: Int, candidate: ByteArray, digest: MessageDigest): Int? {
        val chunk = reusableChunk()
        var offset = 0
        var packetId: Int? = null
        while (offset < length) {
            val size = (length - offset).coerceAtMost(CHUNK_BYTES)
            getBytesOf(buffer, readerIndex + offset, chunk, 0, size)
            // 候选上限可能短于包号，必须在首块被覆盖前按实际读入长度解析。
            if (offset == 0) packetId = readVarInt(chunk, size)
            digest.update(chunk, 0, size)
            val copied = (candidate.size - offset).coerceAtMost(size)
            if (copied > 0) System.arraycopy(chunk, 0, candidate, offset, copied)
            offset += size
        }
        return packetId
    }

    /** 把管线消息识别为平台的 `ByteBuf`；不是 `ByteBuf` 时返回 null。 */
    protected abstract fun byteBufOf(message: Any): Any?

    /** 可读字节数。 */
    protected abstract fun readableBytesOf(buffer: Any): Int

    /** 当前读指针位置（`getBytes` 绝对下标基准）。 */
    protected abstract fun readerIndexOf(buffer: Any): Int

    /** 返回首字节的无符号值。保留原有读取器的批量读取回退，单字节包号不访问线程缓冲。 */
    protected open fun firstByteOf(buffer: Any, index: Int): Int = -1

    /** 从绝对下标 [index] 起读 [length] 字节进 [dst]（从 [dstIndex] 开始写）。 */
    protected abstract fun getBytesOf(buffer: Any, index: Int, dst: ByteArray, dstIndex: Int, length: Int)

    /**
     * 事件循环线程复用 digest 实例，并在每次取用前显式 reset。
     *
     * `digest.digest()` 本身会在计算后复位，但若读取中途抛异常（调用方 runCatching 吞掉），
     * 残留的部分 update 状态会污染下一包的摘要——故与 core 反射版 / Bukkit 直连版一样显式 reset。
     */
    private fun digestOfCurrentThread(): MessageDigest {
        val digest = digestHolder.get() ?: MessageDigest.getInstance(SHA_256).also(digestHolder::set)
        digest.reset()
        return digest
    }

    private fun reusableChunk(): ByteArray =
        chunkHolder.get() ?: ByteArray(CHUNK_BYTES).also(chunkHolder::set)

    private fun varIntScratch(): ByteArray =
        varIntHolder.get() ?: ByteArray(MAX_VAR_INT_BYTES).also(varIntHolder::set)

    /** 手写循环而非 `bytes.take(...).forEachIndexed`：后者每包分配一个装箱的 `List<Byte>`，与热路径零分配相悖。 */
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
     * 十六进制按位查表一次成型；摘要定长 32 字节（64 字符），
     * 线程缓冲复用消除每包一次 char[] 分配；String 构造拷贝内容不留可变状态。
     */
    private fun hex(bytes: ByteArray): String {
        val chars = hexHolder.get() ?: CharArray(SHA256_HEX_CHARS).also(hexHolder::set)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            chars[index * 2] = hexDigits[value ushr 4]
            chars[index * 2 + 1] = hexDigits[value and 0x0F]
        }
        return String(chars, 0, bytes.size * 2)
    }

    private val digestHolder = ThreadLocal<MessageDigest?>()
    private val chunkHolder = ThreadLocal<ByteArray?>()
    private val hexHolder = ThreadLocal<CharArray?>()
    private val varIntHolder = ThreadLocal<ByteArray?>()
    private val hexDigits = "0123456789abcdef".toCharArray()

    private companion object {
        private const val SHA_256 = "SHA-256"
        private const val CHUNK_BYTES = 8 * 1_024
        private const val MAX_VAR_INT_BYTES = 5
        private const val BITS_PER_BYTE = 7
        private const val VALUE_MASK = 0x7F
        private const val CONTINUATION_MASK = 0x80
        private const val SHA256_HEX_CHARS = 64
        private val EMPTY_PAYLOAD = ByteArray(0)
    }
}

/**
 * 代理端原始包回退类型缓存：回退类型字符串只由（平台, 方向, 包 ID）决定。
 *
 * 逐包拼接字符串是包洪流下的实测分配热点；按平台分表，小包 ID 走定长数组槽
 * 避免装箱与哈希，未知编号用独立槽，其他编号用定长替换表。缓存值不可变且回退值幂等，
 * 多 EventLoop 并发写入最坏重复构建一次，不影响正确性。
 */
internal object NettyFallbackPacketTypes {

    private const val SMALL_ID_SLOTS = 4096
    private const val OVERFLOW_SLOTS = 256
    private const val UNKNOWN_PACKET_ID = "unknown"
    private val TABLES = ConcurrentHashMap<String, PlatformTable>()

    fun of(platformId: String, direction: PacketDirection, packetId: Int?): String =
        TABLES.getOrPut(platformId) { PlatformTable(platformId) }.resolve(direction, packetId)

    private class PlatformTable(private val platformId: String) {

        private val directionCount = PacketDirection.values().size
        private val directionNames = Array(directionCount) { PacketDirection.values()[it].name.lowercase() }
        private val slots = Array(directionCount) { arrayOfNulls<String>(SMALL_ID_SLOTS) }
        private val unknown = arrayOfNulls<String>(directionCount)
        private val overflow = Array(directionCount) { arrayOfNulls<OverflowEntry>(OVERFLOW_SLOTS) }

        /** 编号与字符串整体发布；即使多个网络线程覆盖同一槽，也不会读到其他编号的名称。 */
        private data class OverflowEntry(val id: Int, val name: String)

        fun resolve(direction: PacketDirection, packetId: Int?): String {
            if (packetId == null) {
                val index = direction.ordinal
                return unknown[index] ?: build(direction, null).also { unknown[index] = it }
            }
            if (packetId in 0 until SMALL_ID_SLOTS) {
                val row = slots[direction.ordinal]
                return row[packetId] ?: build(direction, packetId).also { row[packetId] = it }
            }
            val row = overflow[direction.ordinal]
            val index = packetId and (row.size - 1)
            val entry = row[index]
            if (entry?.id == packetId) return entry.name
            return build(direction, packetId).also { row[index] = OverflowEntry(packetId, it) }
        }

        private fun build(direction: PacketDirection, packetId: Int?): String =
            "$platformId.raw.${directionNames[direction.ordinal]}.${packetId ?: UNKNOWN_PACKET_ID}"
    }
}
