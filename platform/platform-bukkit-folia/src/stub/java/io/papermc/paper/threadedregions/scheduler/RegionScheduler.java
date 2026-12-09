package io.papermc.paper.threadedregions.scheduler;

import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

/**
 * 编译期桩：镜像 Folia 的 RegionScheduler（公开 API，位于 folia-api）。
 *
 * <p>之所以也做成桩：本模块改用 `ink.ptms.core` 提供 Bukkit API（与主模块一致），
 * 不再引入 folia-api，故 scheduler 子包同样需要桩。
 *
 * <p>**不打包进发行 jar**。
 */
public interface RegionScheduler {

    /**
     * 在位置所属 region 的线程执行任务。
     *
     * <p><b>签名必须与 Folia 完全一致</b>：返回类型 {@link ScheduledTask} 与泛型参数
     * {@code Consumer<ScheduledTask>} 都不能替换成 {@code Object}。
     * 返回类型会写进字节码描述符且不参与泛型擦除，写成 {@code Object} 会让调用点变成
     * {@code (Plugin, Location, Consumer)Ljava/lang/Object;}，
     * 与运行时的 {@code (Plugin, Location, Consumer)LScheduledTask;} 不匹配 →
     * {@code NoSuchMethodError}（曾表现为「世界区块数读取失败」每 tick 刷警告）。
     */
    ScheduledTask run(Plugin plugin, Location location, java.util.function.Consumer<ScheduledTask> task);
}
