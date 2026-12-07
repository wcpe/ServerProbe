package net.minecraft.server.level;

/**
 * 编译期桩：镜像 Mojang 映射下的 ServerLevel，仅供 Java 8 目标编译。
 *
 * <p>只镜像被引用到的 {@code regioniser} 字段（Folia 给 ServerLevel 打的补丁成员）。
 * 真身由服务端提供，字段名与描述符必须一致，否则运行期 NoSuchFieldError。
 * **不打包进发行 jar**。
 */
public class ServerLevel {

    /** 该世界的 regionizer（Folia 补丁字段）。 */
    public final io.papermc.paper.threadedregions.ThreadedRegionizer<
        io.papermc.paper.threadedregions.TickRegions.TickRegionData,
        io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> regioniser = null;
}
