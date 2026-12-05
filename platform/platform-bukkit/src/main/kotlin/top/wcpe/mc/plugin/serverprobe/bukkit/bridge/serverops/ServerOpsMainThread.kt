package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import taboolib.common.platform.function.submit
import org.bukkit.Bukkit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 把「必须在服务器主线程执行」的 Bukkit 调用切回主线程。
 *
 * 业务桥在独立线程池里调 Provider（见 `BusinessProvider` 的线程约定），而 Bukkit API 大多
 * 只能在主线程访问。这里沿用探针既有的 `submit(async = false)` + 限时等待范式
 * （`BukkitBridgeCommandHandler`）：调用线程有界等待，超时即返回可读失败，绝不永久占用业务线程。
 *
 * 已经是主线程时直接执行——避免「主线程等主线程」的死锁。
 */
internal object ServerOpsMainThread {

    /** 最多等多久（秒）。业务桥单条命令预算 5s，这里必须小于它。 */
    private const val TIMEOUT_SECONDS = 4L

    /** 切主线程执行并回传结果；超时/异常以 [ServerOpsFailure] 抛出。 */
    fun <T> call(description: String, block: () -> T): T {
        if (Bukkit.isPrimaryThread()) return block()

        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        submit(async = false) {
            runCatching(block)
                .onSuccess { result.set(it) }
                .onFailure { failure.set(it) }
            latch.countDown()
        }
        if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw ServerOpsFailure("SERVER_BUSY", "$description 等待主线程超时（${TIMEOUT_SECONDS}s）")
        }
        failure.get()?.let { throw it }
        return result.get()
    }
}
