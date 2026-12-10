package net.minecraft.server.v1_16_R3;

/**
 * 1.16 R3 DedicatedServer 编译桩：真实类继承 MinecraftServer，recentTps 声明在父类。
 * 适配器经 widening 赋值到 MinecraftServer 引用后直接 getfield，避免依赖继承链向上解析。
 */
public class DedicatedServer extends MinecraftServer {
}
