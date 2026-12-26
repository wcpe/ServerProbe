package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicLong

/** 用真实握手与可控时钟区分心跳丢失、认证失败和暂时不可用。 */
class BridgeReconnectTest {

    private val now = AtomicLong(1_000)
    private fun client(uri: URI) = MinimalWebSocketClient(uri, 5_000, 5_000, nowMs = now::get)

    @Test
    fun `未发 ping 时不判心跳超时`() {
        assertFalse(client(URI("ws://127.0.0.1:1/ws")).isHeartbeatTimedOut(1_000_000, 1_000))
    }

    @Test
    fun `已发 ping 且 pong 未到超时则判定`() {
        withWebSocketPeer(::client) { client, _ ->
            val pingAt = now.incrementAndGet()
            client.sendPing()
            assertEquals(pingAt, client.lastPingSentAtMs)
            assertFalse(client.isHeartbeatTimedOut(pingAt + 1_000, 1_000))
            assertTrue(client.isHeartbeatTimedOut(pingAt + 1_001, 1_000))
        }
    }

    @Test
    fun `pong 覆盖后不判超时`() {
        withWebSocketPeer(::client) { client, peer ->
            val pingAt = now.incrementAndGet()
            client.sendPing()
            assertTrue(client.isHeartbeatTimedOut(pingAt + 1_001, 1_000))
            val pongAt = now.incrementAndGet()
            // 空 pong 后接一帧文本，readMessage 返回时控制帧已消费。
            peer.getOutputStream().write(byteArrayOf(0x8a.toByte(), 0, 0x81.toByte(), 2, 111, 107))
            assertEquals("ok", client.readMessage())
            assertEquals(pongAt, client.lastPongAtMs)
            assertFalse(client.isHeartbeatTimedOut(pingAt + 10_000_000, 1_000))
        }
    }

    @Test
    fun `关闭心跳判定时不报警`() {
        withWebSocketPeer(::client) { client, _ ->
            val pingAt = now.incrementAndGet()
            client.sendPing()
            assertFalse(client.isHeartbeatTimedOut(pingAt + 10_000_000, 0))
        }
    }

    @Test
    fun `401 握手抛认证失败异常`() {
        assertEquals(401, rejected("401 Unauthorized").statusCode)
    }

    @Test
    fun `503 握手带状态码`() {
        assertEquals(503, rejected("503 Service Unavailable").statusCode)
    }

    @Test
    fun `握手失败消息不泄漏 token`() {
        val failure = rejected("401 Unauthorized", "?token=SECRET-TOKEN-abc123&instance=x")
        assertEquals("HTTP/1.1 401 Unauthorized", failure.statusLine)
        assertEquals("WebSocket 握手被拒绝:状态码 401", failure.message)
    }

    @Test
    fun `握手成功初始化 pong 时刻`() {
        withWebSocketPeer(::client) { client, _ ->
            assertEquals(now.get(), client.lastPongAtMs)
            assertEquals(0L, client.lastPingSentAtMs)
            assertFalse(client.isHeartbeatTimedOut(now.get(), 1_000))
        }
    }

    private fun rejected(status: String, query: String = "") =
        assertThrows(BridgeHandshakeException::class.java) {
            withWebSocketPeer(status = status, query = query) { _, _ -> error("意外握手成功") }
        }
}
