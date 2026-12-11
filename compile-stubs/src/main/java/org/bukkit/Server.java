package org.bukkit;

/**
 * org.bukkit.Server 的编译形状桩（paper 扩展超集）。
 *
 * 仅声明消费方用到的方法；运行期由服务端真实类替代。getTPS/getAverageTickTime/getTickTimes
 * 为 Paper 扩展（spigot 无），签名自引入起未漂移（double[]/double/long[]，无参）。
 */
public interface Server {

    /** Paper 扩展：1m/5m/15m TPS。spigot 无此方法——运行期 invokeinterface 解析失败抛 NoSuchMethodError。 */
    double[] getTPS();

    /** Paper 扩展：平均 tick 毫秒。 */
    double getAverageTickTime();

    /** Paper 扩展：最近 tick 纳秒耗时数组。 */
    long[] getTickTimes();
}
