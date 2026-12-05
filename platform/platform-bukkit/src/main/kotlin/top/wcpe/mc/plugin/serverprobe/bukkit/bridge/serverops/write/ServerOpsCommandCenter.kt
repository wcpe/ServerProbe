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

    /** 一条已注册命令的描述。 */
    data class CommandDescription(
        val name: String,
        val description: String,
        val usage: String,
        val aliases: List<String>,
        val permission: String,
        val plugin: String,
        val namespace: String,
    )

    /** 命令列表回执。 */
    data class CommandListSnapshot(
        val total: Int,
        val commands: List<CommandDescription>,
    )

    /** 全部已注册命令（按主名去重）。 */
    fun commands(): CommandListSnapshot {
        val map = commandMap() ?: throw ServerOpsFailure.unsupported("当前服务端不暴露 CommandMap，无法列出命令")
        val known = ServerOpsReflect.callOn(map, "getKnownCommands") as? Map<*, *>
            ?: throw ServerOpsFailure.unsupported("CommandMap 无法枚举命令")
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        val rows = known.values.asSequence()
            .mapNotNull { value -> (value as? Command)?.takeIf { seen.put(it, true) == null } }
            .take(MAX_COMMANDS)
            .map { describe(it) }
            // 强类型化后直接按字段排序；旧实现 `it["name"]` 是典型的「写完再当 JSON 读回来」。
            .sortedBy { it.name.lowercase() }
            .toList()
        return CommandListSnapshot(total = rows.size, commands = rows)
    }

    /** 一条帮助主题。 */
    data class HelpTopic(
        val name: String,
        val short: String,
        val full: String,
    )

    /** 帮助主题列表回执。 */
    data class HelpSnapshot(
        val total: Int,
        val topics: List<HelpTopic>,
    )

    /** 帮助主题（服务端 HelpMap）。 */
    fun help(): HelpSnapshot {
        val sender = Bukkit.getConsoleSender()
        val topics = runCatching {
            Bukkit.getHelpMap().helpTopics.mapNotNull { topic ->
                topic ?: return@mapNotNull null
                HelpTopic(
                    name = topic.name,
                    short = topic.shortText,
                    full = runCatching { topic.getFullText(sender) }.getOrDefault(""),
                )
            }
        }.getOrDefault(emptyList())
        return HelpSnapshot(total = topics.size, topics = topics)
    }

    /** 控制台命令执行回执。 */
    data class ExecuteReceipt(
        val command: String,
        val accepted: Boolean,
        val note: String,
    )

    /** 以控制台身份执行一条命令。 */
    fun execute(command: String): ExecuteReceipt {
        val trimmed = command.trim().removePrefix("/")
        if (trimmed.isEmpty()) throw ServerOpsFailure.invalid("命令不能为空")
        if (trimmed.contains('\n')) throw ServerOpsFailure.invalid("命令不能包含换行")
        val ok = runCatching { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), trimmed) }.getOrDefault(false)
        return ExecuteReceipt(
            command = trimmed,
            accepted = ok,
            note = if (ok) "服务端已受理（不提供输出回放）" else "服务端未受理：命令不存在或无权限/参数错",
        )
    }

    private fun commandMap(): Any? = ServerOpsReflect.call("getCommandMap")

    private fun describe(command: Command): CommandDescription {
        val plugin = (command as? PluginCommand)?.plugin?.name ?: "server"
        return CommandDescription(
            name = command.name,
            description = command.description,
            usage = command.usage,
            aliases = command.aliases.toList(),
            permission = command.permission.orEmpty(),
            plugin = plugin,
            namespace = command.name.substringBefore(':'),
        )
    }
}
