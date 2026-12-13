package net.minecraft.server.v1_8_R3;

/**
 * 1.8 R3 MinecraftServer 编译桩：recentTps 为 public double[3] 字段，
 * 自 1.8 引入起在 spigot 映射下字段名/描述符未漂移（TpsCommand 与 Essentials 系生态均依赖同形状）。
 */
public class MinecraftServer {
    public double[] recentTps;
}
