package io.papermc.paper.threadedregions;

/**
 * 编译期桩：镜像 Folia 的 TickRegions，仅供 Java 8 目标编译。
 *
 * <p>真身是服务端内部类；本桩只镜像被引用到的成员，描述符必须与真身一致。
 * **不打包进发行 jar**。
 */
public final class TickRegions {

    /** 单个 region 的数据载体。 */
    public static final class TickRegionData
        implements ThreadedRegionizer.ThreadedRegionData<TickRegionData, TickRegionSectionData> {

        /** 该 region 的统计计数（AtomicInteger 支撑，async-safe 只读）。 */
        public RegionStats getRegionStats() {
            throw new UnsupportedOperationException("stub");
        }

        /** 该 region 的调度句柄，用于读取 TickReport。 */
        public TickRegionScheduler.RegionScheduleHandle getRegionSchedulingHandle() {
            throw new UnsupportedOperationException("stub");
        }
    }

    /** region 分节数据（本模块未直接使用，仅为满足泛型上界）。 */
    public static final class TickRegionSectionData
        implements ThreadedRegionizer.ThreadedRegionSectionData {
    }

    /** region 的玩家/实体/区块计数。 */
    public static final class RegionStats {

        public int getEntityCount() {
            throw new UnsupportedOperationException("stub");
        }

        public int getPlayerCount() {
            throw new UnsupportedOperationException("stub");
        }

        public int getChunkCount() {
            throw new UnsupportedOperationException("stub");
        }
    }
}
