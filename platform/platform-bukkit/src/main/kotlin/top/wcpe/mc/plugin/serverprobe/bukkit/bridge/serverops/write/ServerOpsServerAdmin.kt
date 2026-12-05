package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/** 服务级操作：广播、保存、封禁名单、OP 名单、插件启停。 */
internal object ServerOpsServerAdmin {

    /** 全服广播。 */
    fun broadcast(message: String): Map<String, Any?> {
        if (message.isBlank()) throw ServerOpsFailure.invalid("广播内容不能为空")
        Bukkit.broadcastMessage(message)
        return linkedMapOf("message" to message, "online" to Bukkit.getOnlinePlayers().size)
    }

    /** 保存玩家数据与世界（类似 save-all）。 */
    fun saveAll(): Map<String, Any?> {
        Bukkit.savePlayers()
        Bukkit.getWorlds().forEach { world -> runCatching { world.save() } }
        return linkedMapOf("saved" to true, "worlds" to Bukkit.getWorlds().map { it.name })
    }

    /** 封禁名单（玩家 + IP）。 */
    fun bans(): Map<String, Any?> {
        val players = runCatching { Bukkit.getBannedPlayers().mapNotNull { it.name }.sorted() }.getOrDefault(emptyList())
        val ips = runCatching { Bukkit.getIPBans().map { it.toString() }.sorted() }.getOrDefault(emptyList())
        return linkedMapOf("players" to players, "ips" to ips)
    }

    /** 管理员名单。 */
    fun operators(): Map<String, Any?> = linkedMapOf(
        "operators" to Bukkit.getOperators().mapNotNull { it.name }.sorted(),
    )

    /** 启用/禁用一个插件（禁止动探针自己）。 */
    fun togglePlugin(name: String, enabled: Boolean): Map<String, Any?> {
        val plugin: Plugin = Bukkit.getPluginManager().getPlugin(name)
            ?: throw ServerOpsFailure.noKey("插件不存在：$name")
        if (plugin.name.equals("ServerProbe", ignoreCase = true)) {
            throw ServerOpsFailure.unsupported("不能通过本域启停探针自己")
        }
        if (enabled) {
            if (plugin.isEnabled) return linkedMapOf("plugin" to name, "enabled" to true, "changed" to false)
            Bukkit.getPluginManager().enablePlugin(plugin)
        } else {
            if (!plugin.isEnabled) return linkedMapOf("plugin" to name, "enabled" to false, "changed" to false)
            Bukkit.getPluginManager().disablePlugin(plugin)
        }
        return linkedMapOf("plugin" to name, "enabled" to plugin.isEnabled, "changed" to true)
    }
}
