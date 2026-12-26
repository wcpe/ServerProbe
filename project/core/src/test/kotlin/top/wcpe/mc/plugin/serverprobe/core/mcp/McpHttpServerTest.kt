package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.json.Json
import top.wcpe.mc.plugin.serverprobe.core.json.JsonCodec
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL

/** 验证真实 HTTP 层能写出包含嵌套状态的 JSON-RPC 工具响应。 */
class McpHttpServerTest {

    @Test
    fun `server status 经 HTTP JSON RPC 返回结果`() {
        val port = availablePort()
        val originalCodec = Json.codec
        Json.codec = RequestJsonCodec
        val server = McpHttpServer(
            McpSettings(true, "127.0.0.1", port, ""),
            McpJsonRpcDispatcher(StatusToolProvider(), McpJsonWriter::encode),
        )
        server.start()
        try {
            val response = request(port)

            assertEquals(200, response.code)
            assertTrue(response.body.contains("\"result\""), response.body)
            assertTrue(response.body.contains("latestMetricSnapshot"), response.body)
        } finally {
            server.stop()
            Json.codec = originalCodec
        }
    }

    @Test
    fun `定长和分块请求均保留两兆字节上限`() {
        val port = availablePort()
        val server = newServer(port)
        val original = Json.codec
        Json.codec = RequestJsonCodec
        try {
            server.start()
            val limit = 2 * 1024 * 1024
            val bytes = ("{}" + " ".repeat(limit - 1)).toByteArray()
            for (chunked in listOf(false, true)) {
                for (size in limit..limit + 1) {
                    assertEquals(if (size == limit) 200 else 413, post(port, bytes, size, chunked))
                }
            }
        } finally {
            server.stop()
            Json.codec = original
        }
    }

    @Test
    fun `客户端暂停发送时请求体按总时限结束且监听器仍可服务`() {
        val port = availablePort()
        val server = McpHttpServer(
            McpSettings(true, "127.0.0.1", port, ""),
            McpJsonRpcDispatcher(StatusToolProvider(), McpJsonWriter::encode),
            readTimeoutMillis = 300,
        )
        val original = Json.codec
        Json.codec = RequestJsonCodec
        try {
            server.start()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 7500
                socket.getOutputStream().write("POST /mcp HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2\r\n\r\n{".toByteArray())
                val first = try {
                    socket.getInputStream().read()
                } catch (_: SocketException) {
                    // 不同系统上关闭未读完的连接可能返回连接重置。
                    -1
                }
                assertEquals(-1, first)
            }
            assertEquals(200, request(port).code)
        } finally {
            server.stop()
            Json.codec = original
        }
    }

    private fun post(port: Int, bytes: ByteArray, size: Int, chunked: Boolean): Int {
        val connection = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
        try {
            connection.doOutput = true
            connection.readTimeout = 5000
            if (chunked) connection.setChunkedStreamingMode(4096) else connection.setFixedLengthStreamingMode(size)
            connection.outputStream.use { it.write(bytes, 0, size) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun newServer(port: Int) = McpHttpServer(
        McpSettings(true, "127.0.0.1", port, ""),
        McpJsonRpcDispatcher(StatusToolProvider(), McpJsonWriter::encode),
    )

    private fun availablePort(): Int = ServerSocket(0).use { it.localPort }

    private fun request(port: Int): HttpResult {
        val connection = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            doOutput = true
        }
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"server_status"}}"""
        connection.outputStream.use { it.write(body.toByteArray()) }
        return HttpResult(connection.responseCode, connection.inputStream.bufferedReader().use { it.readText() })
    }

    private class StatusToolProvider : McpToolProvider {
        override fun tools(): List<McpTool> = listOf(McpTool("server_status", "读取当前服务器状态"))

        override fun call(name: String, arguments: JsonObject?): Map<String, Any?> {
            require(name == "server_status")
            return linkedMapOf(
                "jvm" to mapOf("heapUsedBytes" to 1024L),
                "classLoading" to mapOf("loadedClassCount" to 12),
                "latestMetricSnapshot" to mapOf("timestamp" to 1L),
            )
        }
    }

    private data class HttpResult(val code: Int, val body: String)

    private object RequestJsonCodec : JsonCodec {
        override fun encode(value: Any?): String = error("本测试只验证 HTTP 请求解析")

        override fun parse(json: String): JsonObject = MapJsonObject(mapOf(
            "jsonrpc" to "2.0",
            "id" to 1,
            "method" to "tools/call",
            "params" to mapOf("name" to "server_status"),
        ))
    }

    private class MapJsonObject(private val values: Map<String, Any?>) : JsonObject {
        override fun getRaw(key: String): Any? = values[key]
        override fun getString(key: String, default: String): String = values[key]?.toString() ?: default
        override fun getInt(key: String, default: Int): Int = values[key] as? Int ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun getDouble(key: String, default: Double): Double = values[key] as? Double ?: default
        override fun getBoolean(key: String, default: Boolean): Boolean = values[key] as? Boolean ?: default
        override fun getStringList(key: String): List<String> = values[key] as? List<String> ?: emptyList()
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun getObject(key: String): JsonObject? = (values[key] as? Map<String, Any?>)?.let(::MapJsonObject)
    }
}
