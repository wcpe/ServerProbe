package top.wcpe.mc.plugin.serverprobe.core.net

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 一个已启动的本地 HTTP 监听句柄（对外只暴露停止能力）。
 *
 * 之所以不直接持有 [HttpServer]：托管模式下必须**零监听**，把 bind 收口到
 * [HttpListenerFactory] 后，单测可以用替身断言"未发生 bind"，而不必真的开端口。
 */
internal interface LocalHttpListener {

    /** 立即停止监听并释放端口。 */
    fun stop()
}

/**
 * 本地 HTTP 监听器工厂（三个监听面的唯一 bind 入口）。
 *
 * ## 为什么要有这一层
 * 协议规格 §3.6 的核心承诺是"托管模式下探针不再监听任何端口"。这个承诺必须可被单测断言，
 * 而 `com.sun.net.httpserver.HttpServer.create` 是静态调用、无法观察；抽出本接口后，
 * 测试注入一个只记录调用次数的替身即可证明"托管模式下一次 bind 都没发生"。
 *
 * ## configure 延迟到 bind 时执行
 * 上下文挂载（[configure]）在 `HttpServer.create` 之后、`start` 之前执行；测试替身可以完全不执行它，
 * 因此断言"未 bind"时不会连带触碰处理器依赖，测试无需构造整套采集管线。
 *
 * ## 零第三方依赖
 * 生产实现 [JdkHttpListenerFactory] 只用 JDK 自带 HttpServer，不引任何库。
 */
internal interface HttpListenerFactory {

    /**
     * 绑定端口并启动监听。
     *
     * @param address 绑定地址（host + port）。
     * @param backlog 等待队列长度。
     * @param configure 上下文挂载回调（在 create 之后、start 之前执行）。
     * @return 已启动的监听句柄。
     */
    fun bind(address: InetSocketAddress, backlog: Int, configure: (HttpServer) -> Unit): LocalHttpListener
}

/** JDK 自带 `com.sun.net.httpserver.HttpServer` 的生产实现（零第三方依赖）。 */
internal class JdkHttpListenerFactory(private val createWorkers: () -> ExecutorService) : HttpListenerFactory {

    override fun bind(address: InetSocketAddress, backlog: Int, configure: (HttpServer) -> Unit): LocalHttpListener {
        val workers = createWorkers()
        var started = false
        var listener: HttpServer? = null
        try {
            val server = HttpServer.create(address, backlog)
            listener = server
            configure(server)
            // 此时 JDK 还没解析请求，无法回 503。Java 8 分派器只在接到 IO 异常时关闭连接；
            // 不能直接抛拒绝异常、静默丢弃任务，或让分派线程自己跑可能阻塞的处理器。
            server.executor = Executor { task ->
                try {
                    workers.execute(task)
                } catch (rejected: RejectedExecutionException) {
                    throw IOException("HTTP 处理队列已满或监听器已关闭", rejected)
                }
            }
            server.start()
            started = true
            return object : LocalHttpListener {
                override fun stop() = release(server, workers)
            }
        } finally {
            if (!started) release(listener, workers)
        }
    }

    private fun release(server: HttpServer?, pool: ExecutorService) {
        try {
            server?.stop(0)
        } finally {
            pool.shutdownNow()
        }
    }
}

/** 三个监听器各自持有一个池，互不挤占线程和队列。 */
internal fun httpWorkers(name: String): ThreadPoolExecutor = ThreadPoolExecutor(
    HTTP_WORKERS, HTTP_WORKERS, IDLE_SECONDS, TimeUnit.SECONDS, ArrayBlockingQueue(HTTP_QUEUE_CAPACITY),
    { task -> Thread(task, name).apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy(),
).apply { allowCoreThreadTimeOut(true) }

private const val HTTP_WORKERS = 4
private const val HTTP_QUEUE_CAPACITY = 8
private const val IDLE_SECONDS = 60L
