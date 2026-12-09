package io.papermc.paper.threadedregions;

import java.util.function.Consumer;

/**
 * 编译期桩：仅用于以 Java 8 目标编译 Folia region 采集实现。
 *
 * <p>真身是 Folia 服务端的内部类，不在任何公开 API 产物里；本桩只镜像被引用到的成员，
 * 方法/字段的描述符必须与真身**逐字节一致**，否则运行期会 NoSuchMethodError。
 *
 * <p>**本类绝不打包进发行 jar**（见 build.gradle.kts 的 stub source set 配置）。
 */
public final class ThreadedRegionizer<R extends ThreadedRegionizer.ThreadedRegionData<R, S>,
    S extends ThreadedRegionizer.ThreadedRegionSectionData> {

    /** 枚举全部 region；真身持读锁，任意线程安全。 */
    public void computeForAllRegions(Consumer<? super ThreadedRegion<R, S>> consumer) {
        throw new UnsupportedOperationException("stub");
    }

    /** 单个 region 的只读视图。 */
    public static final class ThreadedRegion<R extends ThreadedRegionData<R, S>,
        S extends ThreadedRegionSectionData> {

        /** regionizer 分配的 region id。 */
        public final long id = 0L;

        /** 中心区块；region 被 kill 后可能为 null。 */
        public net.minecraft.world.level.ChunkPos getCenterChunk() {
            throw new UnsupportedOperationException("stub");
        }

        /** 该 region 的数据载体（Folia 上是 TickRegionData）。 */
        public R getData() {
            throw new UnsupportedOperationException("stub");
        }
    }

    /** region 数据标记接口。 */
    public interface ThreadedRegionData<R extends ThreadedRegionData<R, S>,
        S extends ThreadedRegionSectionData> {
    }

    /** region 分节数据标记接口。 */
    public interface ThreadedRegionSectionData {
    }
}
