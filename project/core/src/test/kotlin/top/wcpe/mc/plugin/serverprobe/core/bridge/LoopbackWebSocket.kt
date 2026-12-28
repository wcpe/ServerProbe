package top.wcpe.mc.plugin.serverprobe.core.bridge

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 只把建连放到独立线程。握手应答后由用例持有两端，直接写入下一帧或控制背压。
 * 建连失败保留原始异常，任何退出路径都回收监听器、已连接的套接字与工作线程。
 */
internal fun <T> withWebSocketPeer(
    newClient: (URI) -> MinimalWebSocketClient = { MinimalWebSocketClient(it, 5_000, 5_000) },
    status: String = "101 Switching Protocols",
    query: String = "",
    block: (MinimalWebSocketClient, Socket) -> T,
): T = ServerSocket().use { server ->
    server.receiveBufferSize = 4096
    server.soTimeout = 5_000
    server.bind(InetSocketAddress("127.0.0.1", 0))
    val client = newClient(URI("ws://127.0.0.1:${server.localPort}/ws$query"))
    val connect = FutureTask { client.connect() }
    val connector = thread(name = "test-ws-connect", isDaemon = true) { connect.run() }
    try {
        server.accept().use { socket ->
            socket.soTimeout = 5_000
            socket.respondToHandshake(status)
            connect.awaitHandshake()
            block(client, socket)
        }
    } finally {
        client.close()
        connector.join(5_000)
        check(!connector.isAlive) { "WebSocket 握手线程未结束" }
    }
}

private fun FutureTask<Unit>.awaitHandshake() {
    try {
        get(5, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}

internal fun Socket.respondToHandshake(status: String) {
    val reader = getInputStream().bufferedReader(Charsets.US_ASCII)
    val key = generateSequence { reader.readLine() }
        .takeWhile { it.isNotEmpty() }
        .toList()
        .single { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
        .substringAfter(':').trim()
    val response = buildString {
        append("HTTP/1.1 $status\r\n")
        if (status.startsWith("101 ")) {
            val challenge = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
            val digest = MessageDigest.getInstance("SHA-1").digest(challenge.toByteArray(Charsets.US_ASCII))
            append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(digest)}\r\n")
        }
        append("\r\n")
    }
    getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
}
