package org.bukkit.craftbukkit.v1_16_R3;

/**
 * 1.16 R3（1.16.4-1.16.5）CraftServer 编译桩。
 *
 * 实测真实 jar（spigot-1.16.5）形状：getServer() 返回 **DedicatedServer** 而非 MinecraftServer——
 * 这是与 1.8 R3 的签名漂移点（1.8 直接返回 MinecraftServer）。描述符不匹配会让 invokevirtual
 * 解析抛 NoSuchMethodError 并熔断整条 lane，此处形状必须与真实类逐字一致。
 */
public class CraftServer {
    public net.minecraft.server.v1_16_R3.DedicatedServer getServer() {
        throw new UnsupportedOperationException("编译桩不进运行期");
    }
}
