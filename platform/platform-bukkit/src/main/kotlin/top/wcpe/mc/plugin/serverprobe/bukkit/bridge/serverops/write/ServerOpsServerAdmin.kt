package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/**
 * 服务级操作：广播、保存、封禁名单、OP 名单、插件启停。
 *
 * 返回全部是编译期固定键的回执，按强类型规范用 data class 承载；
 * `Json.encode` 逐字段反射产出的字节与旧 `linkedMapOf` 一致。
 */
internal object ServerOpsServerAdmin {

    /** 广播回执：内容 + 当时在线人数。 */
    data class BroadcastReceipt(
        val message: String,
        val online: Int,
    )

    /** 全服广播。 */
    fun broadcast(message: String): BroadcastReceipt {
        if (message.isBlank()) throw ServerOpsFailure.invalid("广播内容不能为空")
        Bukkit.broadcastMessage(message)
        return BroadcastReceipt(message = message, online = Bukkit.getOnlinePlayers().size)
    }

    /** 保存回执：`saved` 恒 true + 实际保存的世界名单。 */
    data class SaveAllReceipt(
        val saved: Boolean,
        val worlds: List<String>,
    )

    /** 保存玩家数据与世界（类似 save-all）。 */
    fun saveAll(): SaveAllReceipt {
        Bukkit.savePlayers()
        Bukkit.getWorlds().forEach { world -> runCatching { world.save() } }
        return SaveAllReceipt(saved = true, worlds = Bukkit.getWorlds().map { it.name })
    }

    /** 封禁名单（玩家 + IP）。 */
    data class BanListSnapshot(
        val players: List<String>,
        val ips: List<String>,
    )

    /** 封禁名单（玩家 + IP）。 */
    fun bans(): BanListSnapshot {
        val players = runCatching { Bukkit.getBannedPlayers().mapNotNull { it.name }.sorted() }.getOrDefault(emptyList())
        val ips = runCatching { Bukkit.getIPBans().map { it.toString() }.sorted() }.getOrDefault(emptyList())
        return BanListSnapshot(players = players, ips = ips)
    }

    /** 管理员名单。 */
    data class OperatorListSnapshot(
        val operators: List<String>,
    )

    /** 管理员名单。 */
    fun operators(): OperatorListSnapshot = OperatorListSnapshot(
        operators = Bukkit.getOperators().mapNotNull { it.name }.sorted(),
    )

    /** 插件启停回执：`changed` 表示这次调用是否真的切换了状态。 */
    data class PluginToggleReceipt(
        val plugin: String,
        val enabled: Boolean,
        val changed: Boolean,
    )

    /** 启用/禁用一个插件（禁止动探针自己）。 */
    fun togglePlugin(name: String, enabled: Boolean): PluginToggleReceipt {
        val plugin: Plugin = Bukkit.getPluginManager().getPlugin(name)
            ?: throw ServerOpsFailure.noKey("插件不存在：$name")
        if (plugin.name.equals("ServerProbe", ignoreCase = true)) {
            throw ServerOpsFailure.unsupported("不能通过本域启停探针自己")
        }
        if (enabled) {
            if (plugin.isEnabled) return PluginToggleReceipt(plugin = name, enabled = true, changed = false)
            Bukkit.getPluginManager().enablePlugin(plugin)
        } else {
            if (!plugin.isEnabled) return PluginToggleReceipt(plugin = name, enabled = false, changed = false)
            Bukkit.getPluginManager().disablePlugin(plugin)
        }
        return PluginToggleReceipt(plugin = name, enabled = plugin.isEnabled, changed = true)
    }
}
