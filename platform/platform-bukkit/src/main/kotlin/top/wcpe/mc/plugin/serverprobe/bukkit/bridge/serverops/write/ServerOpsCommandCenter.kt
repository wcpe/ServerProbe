package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.PluginCommand
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 命令与帮助的读取、以及控制台命令执行。
 *
 * ## 命令列表怎么拿
 *
 * Bukkit 没有公开的「列出全部命令」API，`CommandMap` 只在服务端实现里。
 * 这里反射调用 `getCommandMap()` → `getKnownCommands()`，把别名映射按命令对象去重，
 * 得到「一条命令一行」。拿不到时回 `UNSUPPORTED`，不假装服务端没命令。
 *
 * ## 执行命令
 *
 * 走控制台身份（`Bukkit.getConsoleSender()`）分派，等价于后台敲命令；返回值是
 * 服务端「是否认得并受理」的布尔，不代表命令内部业务成功（Bukkit 不提供输出捕获）。
 * 这是高危动作，manifest 标 `DESTRUCTIVE`。
 */
internal object ServerOpsCommandCenter {

    /** 单次最多列多少条命令（防大服几千条把帧撑爆）。 */
    private const val MAX_COMMANDS = 800

    /** 全部已注册命令（按主名去重）。 */
    fun commands(): Map<String, Any?> {
        val map = commandMap() ?: throw ServerOpsFailure.unsupported("当前服务端不暴露 CommandMap，无法列出命令")
        val known = ServerOpsReflect.callOn(map, "getKnownCommands") as? Map<*, *>
            ?: throw ServerOpsFailure.unsupported("CommandMap 无法枚举命令")
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        val rows = known.values.asSequence()
            .mapNotNull { value -> (value as? Command)?.takeIf { seen.put(it, true) == null } }
            .take(MAX_COMMANDS)
            .map { describe(it) }
            .sortedBy { it["name"].toString().lowercase() }
            .toList()
        return linkedMapOf("total" to rows.size, "commands" to rows)
    }

    /** 帮助主题（服务端 HelpMap）。 */
    fun help(): Map<String, Any?> {
        val sender = Bukkit.getConsoleSender()
        val topics = runCatching {
            Bukkit.getHelpMap().helpTopics.mapNotNull { topic ->
                topic ?: return@mapNotNull null
                linkedMapOf(
                    "name" to topic.name,
                    "short" to topic.shortText,
                    "full" to runCatching { topic.getFullText(sender) }.getOrDefault(""),
                )
            }
        }.getOrDefault(emptyList())
        return linkedMapOf("total" to topics.size, "topics" to topics)
    }

    /** 以控制台身份执行一条命令。 */
    fun execute(command: String): Map<String, Any?> {
        val trimmed = command.trim().removePrefix("/")
        if (trimmed.isEmpty()) throw ServerOpsFailure.invalid("命令不能为空")
        if (trimmed.contains('\n')) throw ServerOpsFailure.invalid("命令不能包含换行")
        val ok = runCatching { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), trimmed) }.getOrDefault(false)
        return linkedMapOf(
            "command" to trimmed,
            "accepted" to ok,
            "note" to if (ok) "服务端已受理（不提供输出回放）" else "服务端未受理：命令不存在或无权限/参数错",
        )
    }

    private fun commandMap(): Any? = ServerOpsReflect.call("getCommandMap")

    private fun describe(command: Command): Map<String, Any?> {
        val plugin = (command as? PluginCommand)?.plugin?.name ?: "server"
        return linkedMapOf(
            "name" to command.name,
            "description" to command.description,
            "usage" to command.usage,
            "aliases" to command.aliases.toList(),
            "permission" to command.permission.orEmpty(),
            "plugin" to plugin,
            "namespace" to command.name.substringBefore(':'),
        )
    }
}
