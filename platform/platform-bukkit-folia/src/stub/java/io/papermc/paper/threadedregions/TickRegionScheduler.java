package io.papermc.paper.threadedregions;

/**
 * 编译期桩：镜像 Folia 的 TickRegionScheduler，仅供 Java 8 目标编译。
 *
 * <p>只镜像被引用到的 {@code RegionScheduleHandle#getTickReport1m}；真身方法内部
 * {@code synchronized(this)}，线程安全。**不打包进发行 jar**。
 */
public final class TickRegionScheduler {

    /** 单个 region 的调度句柄。 */
    public static final class RegionScheduleHandle {

        /** 最近 1 分钟窗口的 tick 报告。 */
        public TickData.TickReportData getTickReport1m(long currTimeNanos) {
            throw new UnsupportedOperationException("stub");
        }
    }
}
