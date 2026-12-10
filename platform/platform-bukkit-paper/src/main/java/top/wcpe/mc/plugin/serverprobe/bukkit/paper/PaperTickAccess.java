package top.wcpe.mc.plugin.serverprobe.bukkit.paper;

import org.bukkit.Bukkit;

/**
 * Paper tick 指标静态通路（编译桩转发）。
 *
 * 全部方法为对 Server 接口的静态直接调用，字节码层是普通 invokeinterface。
 * 在非 Paper 运行时（spigot/craftbukkit 的 Server 接口无这些方法）首次调用抛
 * {@link NoSuchMethodError}；老 Paper 缺个别方法时抛 {@link AbstractMethodError}。
 * 调用方捕获 LinkageError 一次性熔断降级，本类不做任何判定与缓存。
 */
public final class PaperTickAccess {

    private PaperTickAccess() {
    }

    /** Paper `Server#getTPS()`：1m/5m/15m TPS 数组。 */
    public static double[] tps() {
        return Bukkit.getServer().getTPS();
    }

    /** Paper `Server#getAverageTickTime()`：平均 tick 毫秒。 */
    public static double averageTickTimeMs() {
        return Bukkit.getServer().getAverageTickTime();
    }

    /** Paper `Server#getTickTimes()`：最近若干 tick 纳秒耗时。 */
    public static long[] tickTimes() {
        return Bukkit.getServer().getTickTimes();
    }
}
