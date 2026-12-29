package top.wcpe.mc.plugin.serverprobe.bungee.collector

import net.md_5.bungee.api.Callback
import net.md_5.bungee.api.ServerPing
import net.md_5.bungee.api.config.ServerInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 子服 ping 的平台隔离结果，不向方法签名泄露 BungeeCord 类型。 */
internal data class BungeePingResult(val pingMs: Int, val reachable: Boolean)

/**
 * 子服 ping 的异步实现。
 *
 * ## 扫描安全论证
 * `ping` 的签名保持 `Any` 擦除——Bukkit 端 IOC 扫描 `getDeclaredMethods` 不触碰 BungeeCord 类型。
 * 方法体内的 `as ServerInfo` 与 `info.ping(...)` 编译进字节码体，JVM 延迟解析，
 * 只在 BungeeCord 运行期真正执行时才链接；类加载与验证阶段不触发类型装载。
 * [BungeePingCallback] 虽在 superinterface 层面引用 `Callback`（签名级），但它无 `@Service` 注解，
 * IOC 按注解选择性加载（同 jar 内 velocity 签名级类型共存多年不崩即为实证），
 * Bukkit 端永远不会装载它；BungeeCord 端加载时 API 必然在场。
 *
 * `Callback`/`ServerPing`/`ServerInfo.ping(Callback)` 自 BungeeCord 初版即存在且签名从未漂移，
 * 新版（2088+）更是只保留此重载——静态链接覆盖全部支持版本。
 */
internal class BungeeServerPingInvoker(
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** 每个新请求有独立身份。回调只做 CAS，不能覆盖后续轮次或重新插入已清除的缓存。 */
    private class State(val result: BungeePingResult?, val startedAt: Long? = null)

    private val backends = ConcurrentHashMap<String, AtomicReference<State>>()

    @Volatile
    private var stopped = false

    /** 在读取和下轮发起时按单调时钟结算超时，不为每个后端安排定时任务或等待线程。 */
    operator fun get(name: String): BungeePingResult? {
        val state = backends[name]?.get() ?: return null
        return if (stopped) null else resultAt(state, nanoTime())
    }

    private fun resultAt(state: State, now: Long): BungeePingResult? {
        val start = state.startedAt ?: return state.result
        return if (now - start >= TIMEOUT_NS) UNREACHABLE else state.result
    }

    fun ping(name: String, serverInfo: Any) {
        if (stopped) return
        val slot = backends.computeIfAbsent(name) { AtomicReference(State(null)) }
        val previous = slot.get()
        val start = nanoTime()
        if (previous.startedAt != null && start - previous.startedAt < TIMEOUT_NS) return
        val request = State(resultAt(previous, start), start)
        if (!slot.compareAndSet(previous, request)) return
        if (stopped) {
            backends.remove(name, slot)
            return
        }
        val callback = BungeePingCallback { success ->
            val elapsed = nanoTime() - start
            val result = if (success && elapsed in 0 until TIMEOUT_NS) {
                BungeePingResult(TimeUnit.NANOSECONDS.toMillis(elapsed).toInt(), true)
            } else {
                UNREACHABLE
            }
            slot.compareAndSet(request, State(result))
        }
        runCatching { (serverInfo as ServerInfo).ping(callback) }
            .onFailure { slot.compareAndSet(request, State(UNREACHABLE)) }
    }

    fun shutdown() {
        stopped = true
        backends.clear()
    }

    private companion object {
        val TIMEOUT_NS = TimeUnit.SECONDS.toNanos(3)
        val UNREACHABLE = BungeePingResult(-1, false)
    }
}

/** 回调类型仅在 BungeeCord 上加载。 */
internal class BungeePingCallback(private val complete: (Boolean) -> Unit) : Callback<ServerPing> {
    override fun done(result: ServerPing?, error: Throwable?) {
        complete(error == null && result != null)
    }
}
