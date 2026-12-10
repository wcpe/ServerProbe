package org.bukkit;

/** org.bukkit.Bukkit 的编译形状桩（仅静态入口）。 */
public final class Bukkit {

    private Bukkit() {
    }

    /** 服务端实例；签名全版本稳定。 */
    public static Server getServer() {
        throw new UnsupportedOperationException("编译桩不进运行期");
    }
}
