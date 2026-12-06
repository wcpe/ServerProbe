package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsPayload
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 服务端向玩家发消息的几种方式（标题 / 副标题 / 动作栏）。
 *
 * 「对全服说话」是一组独立的展示能力（标题、副标题、动作栏），运维节日活动、
 * 维护通知都靠它。单行聊天广播由 [ServerOpsServerAdmin.broadcast] 承担（`server.broadcast`），
 * 这里不再重复一份。
 *
 * 全都只影响内存里的即时显示，不写任何文件。
 */
internal object ServerOpsMessaging {

    /** 标题回执：实际下发的标题/副标题与接收人数。 */
    data class TitleReceipt(
        val title: String,
        val subtitle: String,
        val recipients: Int,
    )

    /** 动作栏回执：消息与真实送达人数。 */
    data class ActionBarReceipt(
        val message: String,
        val recipients: Int,
    )

    /**
     * 给全服（或指定玩家）发标题 + 副标题。
     *
     * 参数：title 必填；subtitle / fadeIn / stay / fadeOut 可选（单位 tick，默认 10/70/20，
     * 合计 5 秒——Bukkit 默认值比多数人想象的短，所以显式给出来）。
     */
    fun title(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): TitleReceipt {
        val title = ServerOpsPayload.requireString(payload, "title")
        val subtitle = ServerOpsPayload.optionalString(payload, "subtitle") ?: ""
        val fadeIn = ServerOpsPayload.optionalInt(payload, "fadeIn", 0, 200) ?: 10
        val stay = ServerOpsPayload.optionalInt(payload, "stay", 1, 600) ?: 70
        val fadeOut = ServerOpsPayload.optionalInt(payload, "fadeOut", 0, 200) ?: 20
        val target = ServerOpsPayload.optionalString(payload, "player")
        return ServerOpsMainThread.call("发送标题") {
            val recipients = recipientsOf(target)
            for (player in recipients) {
                player.sendTitle(title, subtitle, fadeIn, stay, fadeOut)
            }
            TitleReceipt(title = title, subtitle = subtitle, recipients = recipients.size)
        }
    }

    /** 给全服（或指定玩家）发一条动作栏消息（血条上方那行）。 */
    fun actionBar(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): ActionBarReceipt {
        val message = ServerOpsPayload.requireString(payload, "message")
        val target = ServerOpsPayload.optionalString(payload, "player")
        return ServerOpsMainThread.call("发送动作栏") {
            val recipients = recipientsOf(target)
            var delivered = 0
            var lastError = ""
            for (player in recipients) {
                val result = sendActionBarTo(player, message)
                if (result == null) delivered++ else lastError = result
            }
            /*
             * 无人在线时不算失败：`recipients=0` 是真结果（没人在线就没人收到）。
             * 只有在**确实有人**且一个都没发出去时才报错，并带上各条路径的失败原因——
             * 否则排障时就只能看到「不支持」四个字。
             */
            if (recipients.isNotEmpty() && delivered == 0) {
                throw ServerOpsFailure.unsupported("动作栏发送失败：$lastError")
            }
            ActionBarReceipt(message = message, recipients = delivered)
        }
    }

    /**
     * 给一个玩家发动作栏，返回 null 表示成功，否则返回这条路径的失败原因。
     *
     * ## 为什么要试三条路
     *
     * 动作栏在不同分支上的 API 不一样，而它们**互斥**：
     *
     * | 路径 | 适用 | 为何会失败 |
     * |---|---|---|
     * | Adventure `player.sendActionBar(Component)` | Paper 1.16.5+ | 需构造 `Component`，且方法在接口上 |
     * | `spigot().sendMessage(ChatMessageType.ACTION_BAR, BaseComponent)` | Spigot 1.12+ | Paper 1.18+ **移除了 bungee 的 ChatMessageType**，反射直接 ClassNotFound |
     * | 反射 `sendActionBar(String)` | 少数分支 | 签名各异 |
     *
     * 真机上就是第三条与第二条都失败（Paper 1.20.1），所以补上 Adventure 这条主路。
     */
    private fun sendActionBarTo(player: org.bukkit.entity.Player, message: String): String? {
        // 1) Adventure：Paper 1.16.5+ 的正路。
        val adventure = runCatching {
            val component = ServerOpsReflect.callStatic(
                "net.kyori.adventure.text.Component",
                "text",
                message,
            ) ?: return@runCatching "Component.text 返回 null"
            if (ServerOpsReflect.callOn(player, "sendActionBar", component) == null) {
                return@runCatching "无 sendActionBar(Component)"
            }
            ""
        }.getOrElse { it.message ?: "Adventure 失败" }
        if (adventure.isEmpty()) return null

        // 2) bungee：Spigot 系（Paper 1.18+ 已移除）。
        val bungee = runCatching {
            val actionBar = bungeeActionBarType ?: return@runCatching "无 bungee ChatMessageType（Paper 1.18+ 已移除）"
            val component = ServerOpsReflect.callStatic("net.md_5.bungee.api.chat.TextComponent", "fromLegacyText", message)
            val base = player.spigot() ?: return@runCatching "spigot() 为 null"
            if (ServerOpsReflect.callOn(base, "sendMessage", actionBar, component) == null) {
                return@runCatching "无 sendMessage(type, component)"
            }
            ""
        }.getOrElse { it.message ?: "bungee 失败" }
        if (bungee.isEmpty()) return null

        // 3) 反射同名方法（不同分支签名不同）。
        val direct = runCatching {
            ServerOpsReflect.callOn(player, "sendActionBar", message) != null
        }.getOrDefault(false)
        if (direct) return null

        return "Adventure：$adventure；bungee：$bungee；反射 sendActionBar(String)：未找到"
    }

    /** 目标玩家集合：给了 player 就只发给他，否则全服。 */
    private fun recipientsOf(target: String?): List<org.bukkit.entity.Player> {
        if (target == null) return Bukkit.getOnlinePlayers().toList()
        val player = Bukkit.getPlayerExact(target) ?: throw ServerOpsFailure.noKey("$target 不在本服在线")
        return listOf(player)
    }

    /*
     * bungee 的 ChatMessageType.ACTION_BAR 枚举常量缓存：类只存在与否在进程内不变，
     * 每条消息都 Class.forName 一次是热路径浪费；查不到就永久 null（Paper 1.18+ 已移除该类）。
     */
    private val bungeeActionBarType: Any? by lazy {
        runCatching {
            @Suppress("UNCHECKED_CAST")
            val typeClass = Class.forName("net.md_5.bungee.api.ChatMessageType") as Class<out Enum<*>>
            java.lang.Enum.valueOf(typeClass, "ACTION_BAR")
        }.getOrNull()
    }
}
