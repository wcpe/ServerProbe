package net.minecraft.world.level;

/**
 * 编译期桩：镜像 Mojang 映射下的 ChunkPos，仅供 Java 8 目标编译。
 *
 * <p>只镜像被引用到的两个坐标字段（{@code public final int x/z}）。
 * **不打包进发行 jar**。
 */
public final class ChunkPos {

    public final int x = 0;

    public final int z = 0;
}
