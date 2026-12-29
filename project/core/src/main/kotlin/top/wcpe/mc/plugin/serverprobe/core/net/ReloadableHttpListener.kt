package top.wcpe.mc.plugin.serverprobe.core.net

import com.sun.net.httpserver.HttpServer
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.control.LocalListenerGate
import top.wcpe.mc.plugin.serverprobe.core.control.LocalListenerLauncher
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.net.InetSocketAddress

/** 地址与鉴权必须来自同一轮配置，日志只展示地址。 */
internal data class HttpBinding(val host: String, val port: Int, val token: String, val allowedIps: List<String>) {
    override fun toString(): String = "$host:$port"
}

/** metrics 与 web 共享启停逻辑。启动和热重载都在后台读配置，沿用同一托管闸门。 */
internal class ReloadableHttpListener(
    private val surface: LocalListenerGate.Surface,
    private val label: String,
    private val settings: () -> HttpBinding?,
    private val configure: (HttpServer, HttpBinding) -> Unit,
) {
    private var bound: HttpBinding? = null
    private var server: LocalHttpListener? = null
    private var stopping = false

    @Synchronized
    fun start(awaitDecision: (Long) -> Boolean, apply: () -> Unit) {
        if (stopping) return
        RuntimeConfigHooks.register(surface.label) {
            // 启动线程尚未拿到判定时，由它在判定后直接使用最新配置。
            if (awaitDecision(0L)) apply()
        }
        LocalListenerLauncher(surface, awaitDecision).launch {
            if (!ProbeConfig.awaitLoaded()) ProbeLogger.warn("${label}等待配置就绪超时")
            apply()
        }
    }

    @Synchronized
    fun reconfigure(factory: HttpListenerFactory) {
        if (stopping) return
        val next = settings()?.takeIf { LocalListenerGate.allows(surface) }
        if (bound == next) return
        // 端口不变时也可能轮换了口令。先关闭旧权限，失败时保持关闭并允许下次重试。
        close()
        if (next == null) return
        val listener = factory.bind(InetSocketAddress(next.host, next.port), 0) { configure(it, next) }
        server = listener
        bound = next
        val kept = LocalListenerGate.registerBound(surface) {
            synchronized(this) { if (server === listener) close() }
        }
        if (!kept) {
            close()
            return
        }
        ProbeLogger.info("${label}已启动，监听 $next")
    }

    @Synchronized
    fun stop() {
        stopping = true
        RuntimeConfigHooks.unregister(surface.label)
        close()
    }

    private fun close() {
        val current = server ?: return
        LocalListenerGate.unregisterBound(surface)
        bound = null
        server = null
        current.stop()
        ProbeLogger.info("${label}已停止")
    }
}
