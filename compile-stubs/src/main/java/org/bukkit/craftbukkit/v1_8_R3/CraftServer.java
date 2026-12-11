package org.bukkit.craftbukkit.v1_8_R3;

/**
 * 1.8 R3（1.8.4-1.8.8）CraftServer 编译桩：只声明跨子版本签名从不漂移的 getServer()。
 * 形状与真实类一致（public 方法、相同描述符），运行时链接到真实类解析。
 */
public class CraftServer {
    public net.minecraft.server.v1_8_R3.MinecraftServer getServer() {
        throw new UnsupportedOperationException("编译桩不进运行期");
    }
}
