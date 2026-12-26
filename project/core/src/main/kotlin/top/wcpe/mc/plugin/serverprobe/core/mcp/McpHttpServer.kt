package top.wcpe.mc.plugin.serverprobe.core.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import top.wcpe.mc.plugin.serverprobe.core.json.Json
import top.wcpe.mc.plugin.serverprobe.core.net.JdkHttpListenerFactory
import top.wcpe.mc.plugin.serverprobe.core.net.LocalHttpListener
import top.wcpe.mc.plugin.serverprobe.core.net.httpWorkers
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** JDK HttpServer 上的最小 Streamable HTTP MCP 服务，不引入上游 MCP 实现。 */
class McpHttpServer internal constructor(
    private val settings: McpSettings,
    private val dispatcher: McpJsonRpcDispatcher,
    private val readTimeoutMillis: Long,
) {
    constructor(settings: McpSettings, dispatcher: McpJsonRpcDispatcher) : this(settings, dispatcher, READ_TIMEOUT_MILLIS)

    private var server: LocalHttpListener? = null

    @Synchronized
    fun start() {
        check(server == null) { "MCP HTTP 服务已经启动" }
        val pool = McpReadPool(readTimeoutMillis)
        server = JdkHttpListenerFactory { pool }.bind(InetSocketAddress(settings.host, settings.port), BACKLOG) { http ->
            http.createContext(MCP_PATH, McpHttpHandler(settings.bearerSecret, dispatcher, pool))
        }
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
    }

    private companion object {
        private const val MCP_PATH = "/mcp"
        // Linux 上 backlog=0 会导致 accept 队列为空、连接挂起（Windows 有默认值）；用 64 兼容两平台。
        private const val BACKLOG = 64
        private const val READ_TIMEOUT_MILLIS = 5_000L
    }
}

/** 从工作线程接手请求头开始计时；读完即解除截止，不能中断耗时的工具调用。 */
private class McpReadPool(
    private val timeoutMillis: Long,
    private val workers: ExecutorService = httpWorkers("ServerProbe-MCP"),
) : ExecutorService by workers {
    private val timer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "ServerProbe-MCP-ReadDeadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val current = ThreadLocal<Deadline>()

    override fun execute(command: Runnable) = workers.execute {
        val deadline = Deadline()
        current.set(deadline)
        try {
            command.run()
        } finally {
            // 包括提前返回 401/405/413 后，由 JDK 关闭请求流时隐式读取剩余数据的阶段。
            deadline.finish()
            current.remove()
        }
    }

    fun finishRead(): Boolean = current.get().finish()

    override fun shutdownNow(): List<Runnable> {
        val abandoned = workers.shutdownNow()
        timer.shutdownNow()
        return abandoned
    }

    private inner class Deadline {
        private val owner = Thread.currentThread()
        private val started = System.nanoTime()
        private var finished = false
        private val alarm = timer.schedule({
            synchronized(this) {
                // JDK 的请求流底层为可中断通道；不能在唯一的计时线程上调用可能阻塞的 exchange.close()。
                if (!finished) owner.interrupt()
            }
        }, timeoutMillis, TimeUnit.MILLISECONDS)

        @Synchronized
        fun finish(): Boolean {
            // 与中断互斥，确保迟到的计时回调不会伤及同一线程上的下一次请求。
            finished = true
            alarm.cancel(false)
            return !owner.isInterrupted && System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        }
    }
}

/** 单次 Streamable HTTP 请求：鉴权、限制请求体、JSON-RPC 分发和最小错误响应。 */
private class McpHttpHandler(
    private val secret: String,
    private val dispatcher: McpJsonRpcDispatcher,
    private val pool: McpReadPool,
) : HttpHandler {

    override fun handle(exchange: HttpExchange) {
        // 顶层 HTTP 兜底:任何处理异常都只记日志并回 500,探针绝不能因单请求崩溃,故有意宽捕。
        @Suppress("TooGenericExceptionCaught")
        try {
            val response = process(exchange)
            if (response.body == null) {
                exchange.sendResponseHeaders(response.code, NO_RESPONSE_BODY)
            } else {
                respond(exchange, response.code, response.body)
            }
        } catch (error: Exception) {
            // 截止中断和停服均会关闭底层通道，此时无法再写响应。
            if (Thread.currentThread().isInterrupted) return
            ProbeLogger.error("处理 MCP 请求失败(method=${exchange.requestMethod}, path=${exchange.requestURI.path})", error)
            runCatching { respond(exchange, INTERNAL_ERROR, errorResponse(SERVER_ERROR, "服务器处理 MCP 请求失败")) }
        } finally {
            exchange.close()
        }
    }

    private fun process(exchange: HttpExchange): McpHttpResponse {
        if (exchange.requestMethod != POST) {
            return error(METHOD_NOT_ALLOWED, INVALID_REQUEST, "MCP 端点仅接受 POST 请求")
        }
        if (!McpBearerAuth.matches(exchange.requestHeaders.getFirst(AUTHORIZATION), secret)) {
            return error(UNAUTHORIZED, INVALID_REQUEST, "MCP 鉴权失败")
        }
        // 超限时先写 413，再由外层统一关闭；提前关闭输入流可能卡在 JDK 自动排空剩余数据上。
        val body = readBody(exchange.requestBody) ?: return error(PAYLOAD_TOO_LARGE, INVALID_REQUEST, "MCP 请求体超过上限")
        if (!pool.finishRead()) return error(REQUEST_TIMEOUT, INVALID_REQUEST, "MCP 请求体读取超时")

        val request = runCatching { Json.parse(body) }.getOrElse {
            return error(BAD_REQUEST, PARSE_ERROR, "MCP JSON 请求格式无效")
        }
        val response = dispatcher.dispatch(request, exchange.remoteAddress.address?.hostAddress ?: "未知来源")
        return response?.let { McpHttpResponse(OK, McpJsonWriter.encode(it)) } ?: McpHttpResponse(ACCEPTED, null)
    }

    private fun readBody(stream: java.io.InputStream): String? {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) {
                return output.toString(Charsets.UTF_8.name())
            }
            if (output.size() + count > MAX_REQUEST_BYTES) {
                return null
            }
            output.write(buffer, 0, count)
        }
    }

    private fun respond(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set(CONTENT_TYPE, JSON_CONTENT_TYPE)
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun error(httpCode: Int, rpcCode: Int, message: String): McpHttpResponse =
        McpHttpResponse(httpCode, errorResponse(rpcCode, message))

    private fun errorResponse(code: Int, message: String): String = McpJsonWriter.encode(linkedMapOf(
        "jsonrpc" to "2.0",
        "id" to null,
        "error" to mapOf("code" to code, "message" to message),
    ))

    private companion object {
        private const val POST = "POST"
        private const val AUTHORIZATION = "Authorization"
        private const val CONTENT_TYPE = "Content-Type"
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private const val OK = 200
        private const val ACCEPTED = 202
        private const val BAD_REQUEST = 400
        private const val UNAUTHORIZED = 401
        private const val METHOD_NOT_ALLOWED = 405
        private const val REQUEST_TIMEOUT = 408
        private const val PAYLOAD_TOO_LARGE = 413
        private const val INTERNAL_ERROR = 500
        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
        private const val SERVER_ERROR = -32603
        private const val NO_RESPONSE_BODY = -1L
        private const val MAX_REQUEST_BYTES = 2 * 1_024 * 1_024
        private const val READ_BUFFER_BYTES = 8 * 1_024
    }
}

/** HTTP 状态与响应正文，null 正文表示 JSON-RPC 通知已被接受。 */
private data class McpHttpResponse(val code: Int, val body: String?)
