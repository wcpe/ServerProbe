package top.wcpe.mc.plugin.serverprobe.core.orchestrator

import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 采集器只注册一次。周期为 null 时保留配置钩子而不调度。
 * 平台取消任务后仍可能送达已排队的回调，凭本轮身份丢弃。
 * 执行中的采集自然结束，新一轮不等锁也不与旧一轮重叠。
 */
class ReloadableCollectorTask(
    private val key: String,
    private val period: () -> Long?,
    private val async: Boolean = true,
    private val collect: () -> Unit,
) : PlatformExecutor.PlatformTask {
    private class Schedule(val ticks: Long) {
        lateinit var handle: PlatformExecutor.PlatformTask
    }

    private val busy = AtomicBoolean()
    private var registered = false

    @Volatile
    private var current: Schedule? = null

    internal var schedule: (Long, Boolean, () -> Unit) -> PlatformExecutor.PlatformTask = { ticks, background, run ->
        submit(period = ticks, async = background) { run() }
    }

    fun isRunning(): Boolean = current != null

    @Synchronized
    fun start() {
        if (!registered) {
            registered = true
            RuntimeConfigHooks.register(key, ::reconfigure)
        }
        reconfigure()
    }

    @Synchronized
    fun reconfigure() {
        if (!registered) return
        val ticks = period()
        val previous = current
        if (ticks == previous?.ticks) return
        // 提交失败时保留原有周期，允许下次重载重试。
        val next = ticks?.let(::Schedule)
        if (next != null) {
            // 代理端可能在提交方法返回前就执行首轮。
            current = next
            next.handle = runCatching {
                schedule(next.ticks, async) { runIfCurrent(next) }
            }.onFailure { current = previous }.getOrThrow()
        } else {
            current = null
        }
        previous?.handle?.cancel()
    }

    private fun runIfCurrent(task: Schedule) {
        if (!busy.compareAndSet(false, true)) return
        try {
            if (current === task) collect()
        } finally {
            busy.set(false)
        }
    }

    @Synchronized
    override fun cancel() {
        if (!registered) return
        registered = false
        RuntimeConfigHooks.unregister(key)
        val previous = current
        current = null
        previous?.handle?.cancel()
    }
}
