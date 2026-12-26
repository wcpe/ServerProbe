package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertThrowsExactly
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.DataOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MinimalWebSocketClientLimitsTest {

    @Test
    fun `默认上限允许完整一 MiB 文本帧`() {
        withLargeFrame(limit, fragmented = false) { client ->
            assertEquals(limit, client.readMessage().length)
        }
    }

    @Test
    fun `超出默认上限一字节的帧可完整跳过`() {
        withLargeFrame(limit + 1, fragmented = false) { client ->
            val failure = assertThrows(FrameTooLargeException::class.java) { client.readMessage() }
            assertTrue(failure.payloadSkipped)
        }
    }

    @Test
    fun `分片累计超过一 MiB 时拒绝整条消息`() {
        withLargeFrame(limit, fragmented = true) { client ->
            assertThrowsExactly(IOException::class.java) { client.readMessage() }
        }
    }

    @Test
    fun `超大帧声明长度被上限拦截`() {
        withWebSocketPeer { client, peer ->
            val output = DataOutputStream(peer.getOutputStream())
            output.writeByte(0x81)
            output.writeByte(127)
            output.writeLong(1L shl 32)
            val failure = assertThrows(FrameTooLargeException::class.java) { client.readMessage() }
            assertFalse(failure.payloadSkipped)
        }
    }

    @Test
    fun `未连接时发送返回 false`() {
        val client = MinimalWebSocketClient(URI("ws://127.0.0.1:1"), 200, 200)
        assertFalse(client.sendText("x"))
        assertFalse(client.isConnected())
    }

    @Test
    fun `已连接的空闲读保留 SocketTimeoutException 语义`() {
        withWebSocketPeer({ MinimalWebSocketClient(it, 5_000, readTimeoutMs = 300) }) { client, _ ->
            assertTrue(client.isConnected())
            assertThrows(SocketTimeoutException::class.java) { client.readMessage() }
        }
    }

    /** 并发写入完整载荷，使测试不依赖各平台的 socket 默认缓冲区大小。 */
    private fun withLargeFrame(size: Int, fragmented: Boolean, verify: (MinimalWebSocketClient) -> Unit) {
        withWebSocketPeer { client, peer ->
            val feed = FutureTask {
                val output = DataOutputStream(peer.getOutputStream())
                output.writeByte(if (fragmented) 0x01 else 0x81)
                output.writeByte(127)
                output.writeLong(size.toLong())
                output.write(ByteArray(size))
                if (fragmented) output.write(byteArrayOf(0x80.toByte(), 1, 0))
            }
            val writer = thread(name = "test-ws-frame", isDaemon = true) { feed.run() }
            try {
                verify(client)
                feed.get(5, TimeUnit.SECONDS)
            } finally {
                peer.close()
                writer.join(5_000)
                assertFalse(writer.isAlive)
            }
        }
    }

    private val limit = 1 shl 20
}
