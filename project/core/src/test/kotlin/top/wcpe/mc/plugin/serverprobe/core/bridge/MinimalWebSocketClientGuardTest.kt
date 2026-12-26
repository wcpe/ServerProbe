package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class MinimalWebSocketClientGuardTest {

    @Test
    fun `写阻塞超时被 watchdog 解除`() {
        val now = AtomicLong(1_000)
        withWebSocketPeer(
            newClient = { MinimalWebSocketClient(it, 5_000, 5_000, writeDeadlineMs = 100, nowMs = now::get) },
        ) { client, peer ->
            // 帧远大于线路缓冲区。收到帧头后不再读，写线程必须由 watchdog 解除。
            val write = FutureTask { client.sendText("x".repeat(8 shl 20)) }
            val writer = thread(name = "test-ws-blocked-write", isDaemon = true) { write.run() }
            try {
                assertEquals(0x81, peer.getInputStream().read())
                assertFalse(write.isDone)
                now.addAndGet(100)
                assertFalse(client.checkWriteDeadline())
                now.incrementAndGet()
                assertTrue(client.checkWriteDeadline())
                assertFalse(client.isConnected())
                val failure = assertThrows(ExecutionException::class.java) { write.get(5, TimeUnit.SECONDS) }
                assertTrue(failure.cause is IOException, "关闭连接应中断在途写入")
            } finally {
                client.close()
                writer.join(5_000)
                assertFalse(writer.isAlive)
            }
        }
    }

    /** 未在写时 watchdog 不误报。 */
    @Test
    fun `空闲时 watchdog 不误报`() {
        val client = MinimalWebSocketClient(
            uri = java.net.URI("ws://127.0.0.1:1/ws"),
            connectTimeoutMs = 100,
            readTimeoutMs = 200,
            writeDeadlineMs = 100,
        )
        assertFalse(client.checkWriteDeadline(), "没有在途写时不得判定超时")
    }

    /** 关闭幂等,且重复关闭不抛。 */
    @Test
    fun `关闭幂等`() {
        val client = MinimalWebSocketClient(
            uri = java.net.URI("ws://127.0.0.1:1/ws"),
            connectTimeoutMs = 100,
            readTimeoutMs = 200,
        )
        client.close()
        client.close()
        assertFalse(client.isConnected())
    }
}
