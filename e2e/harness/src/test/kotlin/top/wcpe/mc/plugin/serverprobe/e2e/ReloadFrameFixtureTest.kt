package top.wcpe.mc.plugin.serverprobe.e2e

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReloadFrameFixtureTest {
    @Test
    fun `托管通知不打断重载连接且未知帧保留首次失败原因`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val endpoint = FixtureEndpoint(server, UUID.randomUUID().toString())
        ReloadFrameFixture(endpoint, ReloadFixtureState()).use { fixture ->
            val uri = URI.create(
                "ws://127.0.0.1:${server.localPort}${WsFixtureProtocol.BRIDGE_PATH}" +
                    "?instance=${WsFixtureProtocol.INSTANCE_ID}&token=${endpoint.token}",
            )
            val pong = CompletableFuture<Unit>()
            val listener = object : WebSocket.Listener {
                override fun onPong(webSocket: WebSocket, message: ByteBuffer): CompletionStage<*>? {
                    pong.complete(Unit)
                    return null
                }
            }
            val client = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(uri, listener).get(10, TimeUnit.SECONDS)
            try {
                val events = listOf("identity_migrated", "config_state", "metric_snapshot", "config_applied")
                for (event in events) {
                    client.sendText("""{"type":"event","event":"$event"}""", true).get(10, TimeUnit.SECONDS)
                }
                // 先确认服务端已按顺序处理完所有合法帧，再发送未知事件。
                client.sendPing(ByteBuffer.wrap(byteArrayOf(1))).get(10, TimeUnit.SECONDS)
                pong.get(10, TimeUnit.SECONDS)
                client.sendText("""{"type":"event","event":"unknown"}""", true).get(10, TimeUnit.SECONDS)
                val failure = assertFailsWith<ExecutionException> { fixture.awaitEvidence(10) }
                assertEquals("收到未知重载事件", failure.cause?.message)
            } finally {
                client.abort()
            }
        }
    }
}
