package top.wcpe.mc.plugin.serverprobe.bukkit.nms;

import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.v1_16_R3.CraftServer;

/**
 * Spigot 1.16 R3 簇（1.16.4-1.16.5）NMS tick 静态通路。论证同 {@link Spigot18TickAccess}。
 */
public final class Spigot116TickAccess {

    private Spigot116TickAccess() {
    }

    public static double[] recentTps() {
        return ((CraftServer) Bukkit.getServer()).getServer().recentTps;
    }
}
