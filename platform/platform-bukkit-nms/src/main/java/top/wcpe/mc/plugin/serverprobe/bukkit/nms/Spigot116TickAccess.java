package top.wcpe.mc.plugin.serverprobe.bukkit.nms;

import net.minecraft.server.v1_16_R3.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.v1_16_R3.CraftServer;

/**
 * Spigot 1.16 R3 簇（1.16.4-1.16.5）NMS tick 静态通路。论证同 {@link Spigot18TickAccess}。
 *
 * 1.16 R3 的 getServer() 返回 DedicatedServer（子类），widening 到 MinecraftServer 引用后
 * 读字段——getfield 直接命中 MinecraftServer.recentTps 声明点，不靠继承链向上解析。
 */
public final class Spigot116TickAccess {

    private Spigot116TickAccess() {
    }

    public static double[] recentTps() {
        MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
        return server.recentTps;
    }
}
