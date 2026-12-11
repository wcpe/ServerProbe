package top.wcpe.mc.plugin.serverprobe.bukkit.sampler

import org.bukkit.Bukkit
import top.wcpe.mc.plugin.serverprobe.bukkit.nms.Spigot116TickAccess
import top.wcpe.mc.plugin.serverprobe.bukkit.nms.Spigot18TickAccess
import top.wcpe.mc.plugin.serverprobe.bukkit.paper.PaperTickAccess
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

/**
 * tick 采样的跨版本静态分发门面（反射清零）。
 *
 * 本模块编译期依赖的 Bukkit API(`ink.ptms.core:v12004`)为纯 Spigot 口径,**不包含** Paper 扩展方法,
 * 也无法 import 随版本改包名的 NMS 类。解法为**编译桩静态通路**（platform-bukkit-paper /
 * platform-bukkit-nms 模块,编译期引用 compile-stubs 手写形状,字节码与真身编译产物逐字节一致）:
 *
 * - Paper 全代：`getTPS`/`getAverageTickTime`/`getTickTimes` 接口签名十几年未漂移,
 *   invokeinterface 按名+描述符解析,一个桩吃 Paper 1.8→26.x；
 * - Spigot NMS `recentTps`：按版本串一次性判定簇（1.8 R3 / 1.16 R3,覆盖支持矩阵的全部非 Paper 条目）,
 *   分发到对应簇的静态适配器,checkcast/invokevirtual/getfield 全部延迟链接到运行期真身。
 *
 * 降级模型：每条 lane 独立一次性熔断——非目标运行时首次调用抛 LinkageError 即永久熔断,
 * 不再逐拍重试；运行期环境不变,状态只进不退。全部方法为无副作用纯读取。
 */
object TickReflection {

    /**
     * 反射调用 Paper 的 `Server#getTPS()`。
     *
     * @return TPS 数组([1m, 5m, 15m]);方法不存在或调用异常时返回 null。
     */
    fun paperTps(): DoubleArray? = paperStatic(PaperLane.TPS, PaperTickAccess::tps)

    /**
     * 反射调用 Paper 的 `Server#getAverageTickTime()`。
     *
     * @return 平均 tick 耗时(毫秒);方法不存在或调用异常时返回 null。
     */
    fun paperAverageTickTimeMs(): Double? = paperStatic(PaperLane.AVG_TICK, PaperTickAccess::averageTickTimeMs)

    /**
     * 反射调用 Paper 的 `Server#getTickTimes()`(最近若干 tick 的纳秒耗时数组)。
     *
     * @return 最近 tick 纳秒耗时数组;方法不存在(非 Paper)或调用异常时返回 null。
     */
    fun paperTickTimes(): LongArray? = paperStatic(PaperLane.TICK_TIMES, PaperTickAccess::tickTimes)

    /**
     * 反射读取 NMS `MinecraftServer#recentTps`(无 Paper API 的旧版/纯 CraftBukkit 兜底)。
     *
     * 取数链路:`Bukkit.getServer()`(CraftServer)→ `getServer()`取 `MinecraftServer`实例 →
     * 在其类层级中查找名为 `recentTps`的 `double[]`字段。全程不 import 任何具体版本 NMS 类。
     *
     * M2 完善:字段名在部分映射/混淆环境下可能不是 `recentTps`,届时可补充按类型(double[3])
     * 启发式扫描或 nmsProxy 适配;当前以标准字段名为准,失败即降级 null。
     *
     * @return recentTps 数组([1m, 5m, 15m]);不可用时返回 null。
     */
    fun nmsRecentTps(): DoubleArray? = when (nmsCluster()) {
        NmsCluster.SPIGOT_1_8 -> nmsStatic(NmsLane.S18) { Spigot18TickAccess.recentTps() }
        NmsCluster.SPIGOT_1_16 -> nmsStatic(NmsLane.S116) { Spigot116TickAccess.recentTps() }
        NmsCluster.UNSUPPORTED -> null
    }

    /**
     * 探测 NMS `recentTps`反射链路是否可用(供采样器工厂选路,不取实际值)。
     *
     * @return 链路可解析返回 true,否则 false。
     */
    fun isRecentTpsAvailable(): Boolean = nmsCluster() != NmsCluster.UNSUPPORTED

    /**
     * Paper 静态通路的一次性熔断分发（反射清零）。
     *
     * 三条 lane（TPS/平均 tick/tick 耗时数组）各自独立熔断：非 Paper 运行时时首个调用的
     * invokeinterface 抛 [NoSuchMethodError]，个别老 Paper 缺单方法时抛 [AbstractMethodError]——
     * 两者都是 LinkageError，捕获一次即永久熔断该 lane 降级 NMS 通路，不再逐拍重试。
     * 熔断粒度到方法而非整体：老 Paper 可能缺 getTickTimes 但有 getTPS，整体熔断会误杀可用 lane。
     * 注意区别于「返回 null」——LinkageError 说明方法根本不存在；方法存在而内部异常（理论不上来）
     * 同样按熔断处理，因为接口语义不含受检异常，抛出来的都是链路层问题。
     */
    private inline fun <T> paperStatic(lane: PaperLane, crossinline call: () -> T): T? {
        when (lane.state) {
            LaneState.BROKEN -> return null
            LaneState.OK -> return call()
            LaneState.UNKNOWN -> {
                return try {
                    val value = call()
                    lane.state = LaneState.OK
                    value
                } catch (error: LinkageError) {
                    lane.state = LaneState.BROKEN
                    ProbeLogger.debug("Paper 静态通路 ${lane.name} 不可用(${error.javaClass.simpleName}),该采样项降级 NMS 通路")
                    null
                }
            }
        }
    }

    /** Paper 静态通路三条 lane 的熔断状态机。状态只进不退（UNKNOWN→OK/BROKEN），运行期环境不变。 */
    private enum class PaperLane(@Volatile var state: LaneState) {
        TPS(LaneState.UNKNOWN),
        AVG_TICK(LaneState.UNKNOWN),
        TICK_TIMES(LaneState.UNKNOWN),
    }

    private enum class LaneState { UNKNOWN, OK, BROKEN }

    /**
     * NMS 簇的一次性熔断分发（与 Paper lane 同理）。
     * 分发层已按版本串选定簇，理论不漂移；一旦版本串解析误判或字段形状漂移（如自定义内核改名），
     * getfield 抛 NoSuchFieldError/类链接失败——捕获一次永久熔断该簇，不逐拍重试。
     */
    private inline fun nmsStatic(lane: NmsLane, crossinline call: () -> DoubleArray): DoubleArray? {
        when (lane.state) {
            LaneState.BROKEN -> return null
            LaneState.OK -> return call()
            LaneState.UNKNOWN -> {
                return try {
                    val value = call()
                    lane.state = LaneState.OK
                    value
                } catch (error: LinkageError) {
                    lane.state = LaneState.BROKEN
                    ProbeLogger.debug("NMS 静态通路 ${lane.name} 链接失败(${error.javaClass.simpleName}),该簇 TPS 采样降级不可用")
                    null
                }
            }
        }
    }

    /** NMS 两簇 lane 的熔断状态。 */
    private enum class NmsLane(@Volatile var state: LaneState) {
        S18(LaneState.UNKNOWN),
        S116(LaneState.UNKNOWN),
    }

    /** 运行期 NMS 簇判定：按 Bukkit 版本串一次性解析缓存。 */
    private fun nmsCluster(): NmsCluster {
        nmsClusterCache?.let { return it }
        val version = runCatching { Bukkit.getBukkitVersion() }.getOrNull().orEmpty()
        val cluster = when {
            // 1.8.4-1.8.8 为 v1_8_R3 单簇；1.8.0-1.8.3（R1/R2）不在支持矩阵，
            // 误判时由 lane 熔断兜底降级，不阻断其他采样。
            version.startsWith("1.8.") -> NmsCluster.SPIGOT_1_8
            // 1.16.4-1.16.5 为 v1_16_R3 单簇；1.16.1-1.16.3（R1/R2）同上兜底。
            version.startsWith("1.16.") -> NmsCluster.SPIGOT_1_16
            else -> NmsCluster.UNSUPPORTED
        }
        nmsClusterCache = cluster
        return cluster
    }

    @Volatile
    private var nmsClusterCache: NmsCluster? = null

    private enum class NmsCluster { SPIGOT_1_8, SPIGOT_1_16, UNSUPPORTED }
}
