package top.wcpe.mc.plugin.serverprobe.core.cpu

import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import top.wcpe.mc.plugin.serverprobe.api.model.diagnostics.PluginCpuMetric
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.lang.management.ManagementFactory
import java.lang.management.ThreadMXBean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 运行期 CPU 采样归因(M3,P2)。
 *
 * 周期在异步线程批量采集各线程栈顶的有限帧数，把每个栈帧的类名
 * 经 [PluginClassLoaderRegistry] 归并到插件,得到"各插件样本计数"作为运行期 CPU 占用近似。
 * 这是**轻量采样归因**(spark 模式、无 agent),不替代 spark 火焰图,仅回答"哪个插件运行期
 * 更吃线程"。
 *
 * 聚合口径:维护最近 [ProbeConfig.cpuWindowRounds] 轮的环形计数,输出窗口内各插件累计
 * 样本数与占比([PluginCpuMetric])。
 *
 * 生命周期:作为 IOC [Service],[start] 在 [PostEnable](所有 Bean 就绪)启动周期任务,
 * [stop] 在 [PreDestroy] 取消。默认开启，关闭时不调度。没有已注册插件时跳过本轮 JVM 采样。
 *
 * 线程安全:采样任务在单线程执行,计数用 [ConcurrentHashMap] + [AtomicLong] 兜底并发读。
 */
@Service
class CpuAttributionSampler {

    /** 插件 ClassLoader 注册表,用于栈帧归并。 */
    @Inject
    lateinit var registry: PluginClassLoaderRegistry

    /** 推迟到有可归因插件时才访问 JVM，测试可替换以检查实际采样范围。 */
    internal var threadBeanProvider: () -> ThreadMXBean = ManagementFactory::getThreadMXBean

    /** 定时采样任务句柄;未启动或已停止时为 null。 */
    private var task: PlatformExecutor.PlatformTask? = null

    /** 插件名 → 窗口内累计样本数。 */
    private val pluginCounts = ConcurrentHashMap<String, AtomicLong>()

    /** 窗口内累计总样本数。 */
    private val totalSamples = AtomicLong(0)

    /** 环形窗口:每轮各插件本轮样本数(用于滑动淘汰最旧一轮)。 */
    private val windowRounds = ArrayDeque<Map<String, Long>>()

    /** 是否已启动(避免重复启停)。 */
    private var started = false

    /**
     * 在所有 Bean 就绪后启动周期采样，配置关闭时直接跳过。
     */
    @PostEnable
    fun start() {
        if (started) return
        started = true
        if (!ProbeConfig.cpuEnabled()) {
            ProbeLogger.info("运行期 CPU 归因未启用(cpu.enabled=false),跳过采样")
            return
        }
        val window = ProbeConfig.cpuWindowRounds()
        val period = ProbeConfig.cpuSamplePeriodTicks()
        task = submit(period = period, async = true) {
            runCatching { sample() }
                .onFailure { ProbeLogger.error("CPU 采样失败", it) }
        }
        ProbeLogger.info("已启动运行期 CPU 采样(周期 ${period} ticks,窗口 $window 轮)")
    }

    /**
     * 停止采样任务。
     */
    @PreDestroy
    fun stop() {
        task?.cancel()
    }

    /**
     * 采集当前窗口聚合结果。
     *
     * @param limit 返回的 Top-N 条数。
     * @return 各插件样本计数与占比(按样本数降序);无任何样本时为空列表。
     */
    fun snapshot(limit: Int): List<PluginCpuMetric> {
        val total = totalSamples.get()
        if (total <= 0) return emptyList()
        return pluginCounts.entries
            .sortedByDescending { it.value.get() }
            .take(limit.coerceAtLeast(1))
            .map { (plugin, count) ->
                val n = count.get()
                PluginCpuMetric.builder()
                    .plugin(plugin)
                    .sampleCount(n)
                    .percent(round1(n * 100.0 / total))
                    .build()
            }
    }

    /**
     * 执行一轮采样，逐帧归并计数并滑动淘汰窗口最旧一轮。
     *
     * 单轮失败由上层 runCatching 兜底，不影响后续轮。
     */
    private fun sample() {
        // 代理端当前没有注册器。逐轮判断，允许后续注册或注销插件。
        if (registry.isEmpty()) return
        val bean = threadBeanProvider()
        // Java 8 已支持在 JVM 端限制批量采样深度，避免先生成完整栈再截断。
        val threadInfos = bean.getThreadInfo(bean.allThreadIds, MAX_FRAMES_PER_THREAD)
        val round = HashMap<String, Long>()
        for (info in threadInfos) {
            // 取 ID 与取栈之间已经退出的线程，对应槽位为 null。
            val frames = info?.stackTrace ?: continue
            for (frame in frames) {
                val owner = registry.ownerOf(frame.className)
                if (owner != null) {
                    round.merge(owner, 1L, Long::plus)
                }
            }
        }
        if (round.isEmpty()) return

        // 窗口滑动:本轮入窗,超窗淘汰最旧一轮;淘汰必须**同步回退分母**(totalSamples),
        // 否则分母是全生命周期累计、分子是窗口内计数,占比随运行时间单调衰减(见 Issue #16)
        synchronized(windowRounds) {
            windowRounds.addLast(round)
            if (windowRounds.size > ProbeConfig.cpuWindowRounds()) {
                val oldest = windowRounds.removeFirst()
                oldest.forEach { (plugin, n) ->
                    pluginCounts.getOrPut(plugin) { AtomicLong(0) }.addAndGet(-n)
                }
                totalSamples.addAndGet(-oldest.values.sum())
            }
            var roundTotal = 0L
            round.forEach { (plugin, n) ->
                pluginCounts.getOrPut(plugin) { AtomicLong(0) }.addAndGet(n)
                roundTotal += n
            }
            totalSamples.addAndGet(roundTotal)
        }
    }

    /**
     * 保留一位小数的百分比(用于展示)。
     *
     * @param value 原始百分比(0.0–100.0)。
     * @return 四舍五入到一位小数的百分比。
     */
    private fun round1(value: Double): Double = Math.round(value * 10.0) / 10.0

    private companion object {

        /** 每线程最多参与归并的栈帧数(控制单轮开销)。 */
        private const val MAX_FRAMES_PER_THREAD = 40
    }
}
