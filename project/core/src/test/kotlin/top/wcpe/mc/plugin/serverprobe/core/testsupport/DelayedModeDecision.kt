package top.wcpe.mc.plugin.serverprobe.core.testsupport

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 第一次等待立即超时，后续等待交给用例决定。每个组件的装配线程使用一个实例。 */
internal class DelayedModeDecision(private val await: (Long) -> Boolean) {
    private val retry = CompletableFuture<Thread>()
    private var initial = true

    /** 保留实际装配线程，测试在它第二次请求判定后再发布身份。 */
    fun awaitReady(timeoutMs: Long): Boolean {
        if (initial) {
            initial = false
            return false
        }
        retry.complete(Thread.currentThread())
        return await(timeoutMs)
    }

    /** 只等待真实重试信号，不依赖引导线程的调度速度。 */
    fun awaitRetry(): Thread = retry.get(5, TimeUnit.SECONDS)
}
