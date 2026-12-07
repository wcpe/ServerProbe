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

    /** 在位置所属 region 的线程执行任务；返回 null 表示调度器拒绝（插件已禁用等）。 */
    Object run(Plugin plugin, Location location, java.util.function.Consumer<Object> task);
}
