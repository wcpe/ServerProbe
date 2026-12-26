package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

/**
 * 入站帧长度防护测试（线路治理）。
 *
 * 原实现的 `ByteArray(len.toInt())` 有两处致命缺陷，本测试确保它们不会回归：
 * - `len > Int.MAX_VALUE` 时 `toInt()` 溢出为负 → `NegativeArraySizeException`；
 * - `len` 约 2 GiB 时巨型分配 → `OutOfMemoryError`（`runLoop` 只 catch `Exception` 接不住）。
 *
 * 两者都会打死桥读线程，且桥会永久离线。
 */
class InboundFrameLimitTest {

    /**
     * 构造一个带帧头的服务端帧（未掩码），声明长度由参数指定。
     *
     * 注意：分支判断用 `declared in 0..125` 而非 `declared < 126`——负数会落进前者，
     * 导致只写 1 字节长度而进入错误分支（测试自身会因此失真）。
     */
    private fun frameWithDeclaredLength(declared: Long, actualPayload: ByteArray): ByteArray {
        val header = ByteArrayOutputStream()
        header.write(0x81) // FIN=1, opcode=text
        when {
            declared in 0L..125L -> header.write(declared.toInt())
            declared in 126L..0xFFFFL -> {
                header.write(126)
                header.write(((declared shr 8) and 0xFF).toInt())
                header.write((declared and 0xFF).toInt())
            }
            else -> {
                // 含负数(高位全 1)与 > 0xFFFF 的大长度,统一走 64 位分支
                header.write(127)
                for (shift in intArrayOf(56, 48, 40, 32, 24, 16, 8, 0)) {
                    header.write(((declared ushr shift) and 0xFF).toInt())
                }
            }
        }
        header.write(actualPayload)
        return header.toByteArray()
    }

    /**
     * 载荷可跳过时,异常标记 `payloadSkipped=true`（读循环据此保持连接）。
     */
    @Test
    fun `超限但可跳过时标记为可恢复`() {
        val limit = 32
        // 声明长度 = limit+1(在 4 倍上限内),实际提供完整载荷
        val payload = ByteArray(limit + 1) { 'a'.code.toByte() }
        val bytes = frameWithDeclaredLength((limit + 1).toLong(), payload)

        val error = readError(bytes, maxInboundBytes = limit)
        assertTrue(error.payloadSkipped, "载荷可跳过时应标记 payloadSkipped=true")
    }

    /**
     * 声明长度大到不该硬跳时,标记 `payloadSkipped=false`（读循环据此重连）。
     *
     * 这条防的是"把畸形帧放大成带宽消耗"：对 2 GiB 声明长度做跳过等于 DoS 放大器。
     */
    @Test
    fun `超限且不可跳过时标记为不可恢复`() {
        val limit = 32
        // 声明长度远超 4 倍上限
        val declared = limit.toLong() * 8
        val bytes = frameWithDeclaredLength(declared, ByteArray(0))

        val error = readError(bytes, maxInboundBytes = limit)
        assertFalse(error.payloadSkipped, "声明长度过大时不应尝试跳过")
    }

    /** 长度字段溢出为负(64 位高位全 1)时也必须拒绝,且不得抛 NegativeArraySizeException。 */
    @Test
    fun `长度溢出为负被拒绝`() {
        // 必须走 64 位长度分支(127 哨兵 + 8 字节 0xFF),不能用 declared<126 的分支。
        val bytes = frameWithDeclaredLength(-1L, ByteArray(0))
        val error = readError(bytes, maxInboundBytes = 1024)
        assertFalse(error.payloadSkipped, "负长度不可跳过")
    }

    /** 正常帧不受影响。 */
    @Test
    fun `正常帧可读取`() {
        val payload = "hello".toByteArray()
        val bytes = frameWithDeclaredLength(payload.size.toLong(), payload)
        assertEquals("hello", readMessage(bytes, maxInboundBytes = 1024))
    }

    private fun readError(bytes: ByteArray, maxInboundBytes: Int) =
        assertThrows(FrameTooLargeException::class.java) { readMessage(bytes, maxInboundBytes) }

    private fun readMessage(bytes: ByteArray, maxInboundBytes: Int): String =
        withWebSocketPeer({ MinimalWebSocketClient(it, 5_000, 5_000, maxInboundBytes = maxInboundBytes) }) { client, peer ->
            peer.getOutputStream().write(bytes)
            client.readMessage()
        }
}
