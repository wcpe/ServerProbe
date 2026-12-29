package top.wcpe.mc.plugin.serverprobe.core.cpu

import taboolib.common.platform.function.submit
import top.wcpe.mc.plugin.serverprobe.api.model.diagnostics.PluginCpuMetric
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.lang.management.ManagementFactory
import java.lang.management.ThreadMXBean
import java.util.concurrent.TimeUnit

/**
 * 按线程栈中归属各插件的帧数估算样本占比。只有调试模式开启 CPU 归因时才安排周期抓栈。
 * 生产模式允许手动异步抓取一轮，[snapshot] 始终只读，命令和指标抓取不会隐式采样。
 */
@Service
class CpuAttributionSampler {

    @Inject
    lateinit var registry: PluginClassLoaderRegistry

    internal var threadBeanProvider: () -> ThreadMXBean = ManagementFactory::getThreadMXBean
    internal var nanoTime: () -> Long = System::nanoTime

    /** 周期为零时仅投递一次。返回取消操作，便于在没有平台运行时的测试中控制排队和取消。 */
    internal var scheduleAsync: (Long, () -> Unit) -> Runnable = { period, action ->
        val task = submit(async = true, period = period) { action() }
        Runnable { task.cancel() }
    }

    @Volatile
    private var current: Window? = null
    private var started = false
    private var periodic: Runnable? = null
    private var pending: Runnable? = null
    private var collecting = false
    private var lastManual: Long? = null

    @PostEnable
    @Synchronized
    fun start() {
        if (started) return
        RuntimeConfigHooks.register(HOOK, ::reconfigure)
        started = true
        reconfigure()
    }

    /** 同一配置重复下发时保留现有窗口。变更后旧任务即使已开始，也只能写入已撤下的窗口。 */
    @Synchronized
    fun reconfigure() {
        if (!started) return
        val period = if (ProbeConfig.cpuEnabled()) ProbeConfig.cpuSamplePeriodTicks() else 0L
        val rounds = if (period > 0L) ProbeConfig.cpuWindowRounds() else 1
        val scheduled = period == 0L || periodic != null
        if (current?.period == period && current?.capacity == rounds && scheduled) return
        cancelTasks()
        val window = Window(period, rounds)
        current = window
        if (period > 0L) periodic = scheduleAsync(period) { collect(window, manual = false) }
    }

    /** 是否已调度周期采样，手动抓取不改变该状态。 */
    @Synchronized
    fun isSampling(): Boolean = periodic != null

    /** 全服共享一秒冷却。无注册插件、已在途、尚未启动或已停机时不提交。 */
    @Synchronized
    fun sampleOnce(): Boolean {
        val window = current ?: return false
        if (pending != null || collecting || registry.isEmpty()) return false
        val now = nanoTime()
        if (lastManual?.let { now - it < MANUAL_COOLDOWN_NS } == true) return false
        pending = runCatching { scheduleAsync(0L) { collect(window, manual = true) } }.getOrNull() ?: return false
        lastManual = now
        return true
    }

    @PreDestroy
    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        RuntimeConfigHooks.unregister(HOOK)
        cancelTasks()
    }

    private fun cancelTasks() {
        current = null
        periodic?.run()
        periodic = null
        pending?.run()
        pending = null
    }

    /** 读取最近完成的窗口。prod 下窗口只有最近一次手动采样。 */
    fun snapshot(limit: Int): List<PluginCpuMetric> = current?.result?.take(limit.coerceAtLeast(1)).orEmpty()

    /** 锁内只做任务认领，绝不持锁抓栈或等待另一个采样结束。 */
    private fun collect(window: Window, manual: Boolean) {
        synchronized(this) {
            if (window !== current) return
            if (manual) pending = null
            if (pending != null || collecting) return
            collecting = true
        }
        try {
            runCatching { window.record(sample()) }.onFailure { ProbeLogger.error("CPU 采样失败", it) }
        } finally {
            synchronized(this) { collecting = false }
        }
    }

    private fun sample(): Map<String, Long> {
        // 代理端目前没有注册器。逐轮判断，允许后续注册或注销插件。
        if (registry.isEmpty()) return emptyMap()
        val bean = threadBeanProvider()
        // Java 8 已支持在 JVM 端限制批量采样深度，避免先生成完整栈再截断。
        val threadInfos = bean.getThreadInfo(bean.allThreadIds, MAX_FRAMES_PER_THREAD)
        val round = HashMap<String, Long>()
        for (info in threadInfos) {
            // 取 ID 与取栈之间已经退出的线程，对应槽位为 null。
            val frames = info?.stackTrace ?: continue
            for (frame in frames) {
                val owner = registry.ownerOf(frame.className) ?: continue
                round.merge(owner, 1L, Long::plus)
            }
        }
        return round
    }

    /** 每个窗口只有一个异步写者，读者只看发布后的完整列表。 */
    private class Window(val period: Long, val capacity: Int) {
        private val rounds = ArrayDeque<Map<String, Long>>()
        private val counts = HashMap<String, Long>()

        @Volatile
        var result: List<PluginCpuMetric> = emptyList()
            private set

        fun record(round: Map<String, Long>) {
            rounds.addLast(round)
            if (rounds.size > capacity) {
                rounds.removeFirst().forEach { (plugin, n) ->
                    val remaining = counts.getValue(plugin) - n
                    if (remaining > 0) counts[plugin] = remaining else counts.remove(plugin)
                }
            }
            round.forEach { (plugin, n) -> counts.merge(plugin, n, Long::plus) }
            // 从现有计数求和，淘汰时分子分母保持一致（Issue #16）。
            val total = counts.values.sum()
            result = counts.entries.sortedByDescending { it.value }.map { (plugin, n) ->
                PluginCpuMetric.builder()
                    .plugin(plugin)
                    .sampleCount(n)
                    .percent(Math.round(n * 1000.0 / total) / 10.0)
                    .build()
            }
        }
    }

    private companion object {
        const val HOOK = "CPU"
        const val MAX_FRAMES_PER_THREAD = 40
        val MANUAL_COOLDOWN_NS = TimeUnit.SECONDS.toNanos(1)
    }
}
