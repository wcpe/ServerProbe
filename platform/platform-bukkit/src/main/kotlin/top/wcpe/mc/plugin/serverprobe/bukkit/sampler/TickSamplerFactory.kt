package top.wcpe.mc.plugin.serverprobe.bukkit.sampler

import taboolib.platform.Folia
import top.wcpe.mc.plugin.serverprobe.api.sampler.ServerTickSampler
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaTickSamplerLoader

/**
 * tick 采样器工厂:按运行环境探测并装配唯一的 [ServerTickSampler]。
 *
 * 选路优先级(从高到低):
 * 1. **Folia**([Folia.isFolia]):global region tick 健康度(原生 TickData 口径)→
 *    [FoliaTickSamplerLoader] 按名装配的实现;装配失败时降级 [UnavailableTickSampler];
 * 2. **Paper**:[TickReflection.paperTps] 反射可取到 TPS → [PaperTickSampler];
 * 3. **Legacy**:NMS `recentTps`反射链路可用([TickReflection.isRecentTpsAvailable])→ [LegacyTickSampler];
 * 4. **Self**:以上皆不可用 → [SelfTickSampler](最终兜底)。
 *
 * 其中 Legacy/Self 依赖自建 [TickClock] 喂样本;Paper 路径 1.16 之前缺原生 MSPT API,亦以共享
 * [TickClock]/[MsptHistogram] 兜底估算(现代 Paper 上样本不被消费)。时钟统一经
 * [TickSamplerSelection.clock] 交回调用方驱动启停;仅 Folia 路径 [clock] 为 null。
 */
object TickSamplerFactory {

    /**
     * 探测环境并创建采样器装配结果。
     *
     * @return 采样器及其(可选的)tick 时钟。
     */
    fun create(): TickSamplerSelection {
        if (Folia.isFolia) {
            // Folia 无全局主线程,「全局 TPS」语义为 global region 的 tick 健康度
            // (原生 TickData,与官方 /tps 同口径);实现类引用服务端内部类型,按名装配。
            val sampler = FoliaTickSamplerLoader.load() ?: UnavailableTickSampler()
            return TickSamplerSelection(sampler, null)
        }
        if (TickReflection.paperTps() != null) {
            // Paper 路径 TPS 走官方 API;1.16 之前的 Paper 缺 MSPT API,以自建直方图兜底
            // (现代 Paper 上直方图样本不被消费,时钟开销为每 tick 一次纳秒读取)。
            val histogram = MsptHistogram()
            val clock = TickClock(histogram)
            return TickSamplerSelection(PaperTickSampler(histogram), clock)
        }
        // Legacy / Self 共享同一直方图与时钟
        val histogram = MsptHistogram()
        val clock = TickClock(histogram)
        return if (TickReflection.isRecentTpsAvailable()) {
            TickSamplerSelection(LegacyTickSampler(histogram), clock)
        } else {
            TickSamplerSelection(SelfTickSampler(clock), clock)
        }
    }
}

/**
 * 采样器装配结果。
 *
 * @property sampler 选中的 tick 采样器。
 * @property clock 该采样器依赖的 tick 时钟;Paper/Folia 路径无需时钟,为 null。
 */
data class TickSamplerSelection(
    val sampler: ServerTickSampler,
    val clock: TickClock?
)
