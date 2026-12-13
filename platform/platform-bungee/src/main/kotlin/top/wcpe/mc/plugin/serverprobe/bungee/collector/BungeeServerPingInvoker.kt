package top.wcpe.mc.plugin.serverprobe.bungee.collector

import net.md_5.bungee.api.Callback
import net.md_5.bungee.api.ServerPing
import net.md_5.bungee.api.config.ServerInfo
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 子服 ping 的平台隔离结果，不向方法签名泄露 BungeeCord 类型。 */
internal data class BungeePingResult(val pingMs: Int, val reachable: Boolean)

/**
 * 子服 ping 的静态实现（反射清零）。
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
internal object BungeeServerPingInvoker {

    /** 发起一次 ping，并在调用方给定的后台等待上限内返回结果。 */
    fun ping(serverInfo: Any, timeout: Long, unit: TimeUnit): BungeePingResult {
        val startedAt = System.nanoTime()
        return runCatching {
            val info = serverInfo as ServerInfo
            val completion = CompletableFuture<Throwable?>()
            info.ping(BungeePingCallback(completion))
            val error = completion.get(timeout, unit)
            if (error == null) reachableResult(startedAt) else unreachableResult()
        }.getOrElse { unreachableResult() }
    }

    /** 把纳秒计时转换为非负毫秒 RTT。 */
    private fun reachableResult(startedAt: Long): BungeePingResult {
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        return BungeePingResult(elapsed.coerceAtLeast(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), true)
    }

    /** 统一不可达结果。 */
    private fun unreachableResult() = BungeePingResult(UNREACHABLE_PING_MS, false)

    private const val UNREACHABLE_PING_MS = -1
}

/** `ping` 回调的静态实现：只在 BungeeCord 运行期装载（见 [BungeeServerPingInvoker] 论证）。 */
internal class BungeePingCallback(
    private val completion: CompletableFuture<Throwable?>,
) : Callback<ServerPing> {

    override fun done(result: ServerPing?, error: Throwable?) {
        completion.complete(error)
    }
}
