package org.bukkit.craftbukkit.v1_16_R3;

/** 1.16 R3（1.16.4-1.16.5）CraftServer 编译桩，同 1.8 R3 论证。 */
public class CraftServer {
    public net.minecraft.server.v1_16_R3.MinecraftServer getServer() {
        throw new UnsupportedOperationException("编译桩不进运行期");
    }
}
