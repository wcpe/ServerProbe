package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.ban.ProfileBanList
import org.bukkit.profile.PlayerProfile

/**
 * 现代 profile 封禁 API 的隔离边界（Bukkit 1.20+ 的 `org.bukkit.profile` 体系）。
 *
 * ## 为什么单独一个文件
 *
 * 本类的常量池直接引用 `org.bukkit.ban.ProfileBanList` / `org.bukkit.profile.PlayerProfile`。
 * 这两个类型在 1.20 之前的服务端不存在——只要本类不被加载就无所谓，
 * 所以全部直接引用都收在这里，[ServerOpsControl] 先用字符串探测确认类存在、
 * 确认 banList 确实是 profile 实现后才触碰本对象。老内核走 legacy 字符串路径，
 * JVM 永远不会解析本类，也就不会因缺类而 linkage 失败。
 *
 * Paper 的封禁列表在运行态以 profile 为键；把 String 传给泛型重载会在桥接方法里
 * ClassCastException。统一经标准 Bukkit 档案对象写入，既不走 Paper 专有 API，也不碰字符串命令。
 */
internal object ServerOpsModernBans {

    /*
     * 探测 profile 封禁体系类型是否存在于当前内核。只用字符串形式的 Class.forName，
     * 不在本方法引用类型本体——老内核调用它也是安全的。
     * 两个类型与 `Bukkit.createPlayerProfile` 同属一批 API 引入，类型在即方法在。
     */
    fun apiPresent(): Boolean = runCatching {
        Class.forName("org.bukkit.ban.ProfileBanList")
        Class.forName("org.bukkit.profile.PlayerProfile")
        true
    }.getOrDefault(false)

    /** 当前封禁列表是否是 profile 实现。 */
    fun isProfileBanList(banList: Any): Boolean = banList is ProfileBanList

    /** 以标准档案对象写入一条永久封禁。 */
    fun ban(banList: Any, name: String, reason: String) {
        val profile = profileOf(name)
        (banList as ProfileBanList).addBan(profile, reason, null as java.util.Date?, null)
    }

    /** 移除一条已存在的封禁条目（现代 `BanEntry.remove`）。 */
    fun removeEntry(entry: org.bukkit.BanEntry<*>) {
        entry.remove()
    }

    private fun profileOf(name: String): PlayerProfile {
        val offline = Bukkit.getOfflinePlayer(name)
        return Bukkit.createPlayerProfile(offline.uniqueId, offline.name ?: name)
    }
}
