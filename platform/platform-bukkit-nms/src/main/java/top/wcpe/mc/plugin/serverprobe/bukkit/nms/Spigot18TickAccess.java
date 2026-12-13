package top.wcpe.mc.plugin.serverprobe.bukkit.nms;

import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.v1_8_R3.CraftServer;

/**
 * Spigot 1.8 R3 簇（1.8.x）NMS tick 静态通路。
 *
 * 字节码只含 checkcast/invokevirtual/getfield，全部按名+描述符延迟链接——
 * 本类只在分发层确认运行时是 1.8 簇后才会被装载，链接目标必然在场。
 */
public final class Spigot18TickAccess {

    private Spigot18TickAccess() {
    }

    public static double[] recentTps() {
        return ((CraftServer) Bukkit.getServer()).getServer().recentTps;
    }
}
