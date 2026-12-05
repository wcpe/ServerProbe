package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.World

/**
 * `serverops` 的即时生效动作：游戏规则、世界参数、白名单与玩家治理。
 *
 * ## 和配置文件的区别（刻意分成两条路）
 *
 * 这里每一个动作都走 **Bukkit API**，改完当场生效；而 [ServerOpsConfigStore] 改的是磁盘上的
 * `spigot.yml` / `server.properties`，要重启才读。面板把两类分开呈现，不会让运维以为
 * 「改了 server.properties 的端口，服已经换端口了」。
 *
 * ## 必须主线程
 *
 * 所有方法都由 [ServerOpsMainThread] 在主线程调用；这里不再自己调度。
 */
internal object ServerOpsControl {

    /** 允许的世界内时间别名。 */
    private val TIME_ALIASES = mapOf(
        "day" to 1000L,
        "noon" to 6000L,
        "sunset" to 12000L,
        "night" to 13000L,
        "midnight" to 18000L,
        "sunrise" to 23000L,
    )

    /** 玩家治理动作白名单。 */
    private val PLAYER_ACTIONS = setOf("kick", "op", "deop", "ban", "pardon")

    /** 设置游戏规则：[worldName] 为空时对所有世界生效。 */
    @Suppress("DEPRECATION") // getGameRuleValue/setGameRuleValue 是跨版本可用的那对 API
    fun setGamerule(worldName: String?, rule: String, value: String): Map<String, Any?> {
        if (rule.isBlank()) throw ServerOpsFailure.invalid("缺少参数 rule")
        val worlds = targetWorlds(worldName)
        val changed = ArrayList<String>()
        for (world in worlds) {
            val supported = runCatching { world.getGameRuleValue(rule) }.getOrNull()
            if (supported == null) continue
            val ok = runCatching { world.setGameRuleValue(rule, value) }.getOrDefault(false)
            if (ok) changed.add(world.name)
        }
        if (changed.isEmpty()) throw ServerOpsFailure.unsupported("没有世界接受游戏规则 $rule（名称拼错或本版本不支持）")
        return linkedMapOf("rule" to rule, "value" to value, "worlds" to changed)
    }

    /** 一次世界参数调整（入参打包，避免函数签名过长）。 */
    data class WorldUpdate(
        val world: String,
        val difficulty: String?,
        val pvp: Boolean?,
        val autoSave: Boolean?,
        val time: String?,
        val weather: String?,
    )

    /** 调整世界参数（难度/PVP/自动保存/时间/天气）；未给出的项不动。 */
    fun updateWorld(update: WorldUpdate): Map<String, Any?> {
        val world = Bukkit.getWorld(update.world) ?: throw ServerOpsFailure.invalid("世界不存在：" + update.world)
        val difficulty = update.difficulty?.let { value ->
            runCatching { Difficulty.valueOf(value.uppercase()) }.getOrNull()
                ?: throw ServerOpsFailure.invalid("非法的难度：" + value)
        }
        val time = update.time?.let(::parseTime)
        if (update.weather != null) validateWeather(update.weather)
        val applied = ArrayList<String>()
        if (difficulty != null) {
            world.difficulty = difficulty
            applied.add("difficulty")
        }
        if (update.pvp != null) {
            world.pvp = update.pvp
            applied.add("pvp")
        }
        if (update.autoSave != null) {
            world.isAutoSave = update.autoSave
            applied.add("autoSave")
        }
        if (time != null) {
            world.time = time
            applied.add("time")
        }
        if (update.weather != null) {
            applyWeather(world, update.weather)
            applied.add("weather")
        }
        return linkedMapOf(
            "world" to world.name,
            "applied" to applied,
            "difficulty" to runCatching { world.difficulty.name }.getOrDefault(""),
            "pvp" to runCatching { world.pvp }.getOrDefault(false),
            "time" to runCatching { world.time }.getOrDefault(0L),
        )
    }

    /** 白名单开关与增删；[player] 在 enable/disable 时可省略。 */
    fun updateWhitelist(action: String, player: String?): Map<String, Any?> {
        val command = when (action.lowercase()) {
            "enable" -> "whitelist on"
            "disable" -> "whitelist off"
            "add" -> "whitelist add " + requirePlayer(player)
            "remove" -> "whitelist remove " + requirePlayer(player)
            else -> throw ServerOpsFailure.invalid("未知白名单动作：" + action)
        }
        val ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)
        if (!ok) throw ServerOpsFailure("COMMAND_FAILED", "指令执行失败：" + command)
        return linkedMapOf(
            "action" to action,
            "command" to command,
            "enabled" to runCatching { Bukkit.hasWhitelist() }.getOrDefault(false),
            "players" to runCatching { Bukkit.getWhitelistedPlayers().map { it.name.orEmpty() }.filter { it.isNotEmpty() } }
                .getOrDefault(emptyList()),
        )
    }

    /** 玩家治理：kick / op / deop / ban / pardon。 */
    fun playerAction(action: String, player: String, reason: String): Map<String, Any?> {
        val name = player.trim()
        val verb = action.lowercase()
        if (name.isEmpty() || verb !in PLAYER_ACTIONS) throw ServerOpsFailure.invalid("未知玩家动作或缺少 player：" + action)
        val ok: Boolean = when (verb) {
            "kick" -> Bukkit.getPlayerExact(name)?.let { online ->
                online.kickPlayer(reason.ifBlank { "已被管理员请出服务器" })
                true
            } ?: false
            "ban" -> {
                val command = if (reason.isNotBlank()) "ban " + name + " " + reason else "ban " + name
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)
            }
            else -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "$verb $name")
        }
        if (!ok) throw ServerOpsFailure("COMMAND_FAILED", "执行失败或目标不在线：" + verb + " " + name)
        return linkedMapOf("player" to name, "action" to verb, "ok" to true)
    }

    private fun targetWorlds(worldName: String?): List<World> {
        if (worldName.isNullOrBlank()) return Bukkit.getWorlds()
        val world = Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.invalid("世界不存在：" + worldName)
        return listOf(world)
    }

    private fun requirePlayer(player: String?): String {
        val name = player?.trim().orEmpty()
        if (name.isEmpty()) throw ServerOpsFailure.invalid("该动作需要参数 player")
        if (name.any { it.isWhitespace() }) throw ServerOpsFailure.invalid("玩家名不能包含空白字符")
        return name
    }

    private fun parseTime(raw: String): Long {
        val text = raw.trim().lowercase()
        TIME_ALIASES[text]?.let { return it }
        val value = text.toLongOrNull() ?: throw ServerOpsFailure.invalid("时间只接受 0..24000 或 day/noon/night/midnight 等别名")
        if (value !in 0L..24000L) throw ServerOpsFailure.invalid("时间必须在 0..24000")
        return value
    }

    private fun validateWeather(weather: String) {
        if (weather.trim().lowercase() !in setOf("clear", "rain", "thunder")) {
            throw ServerOpsFailure.invalid("天气只接受 clear / rain / thunder")
        }
    }

    private fun applyWeather(world: World, weather: String) {
        when (weather.trim().lowercase()) {
            "clear" -> {
                world.setStorm(false)
                world.isThundering = false
            }
            "rain" -> {
                world.setStorm(true)
                world.isThundering = false
            }
            "thunder" -> {
                world.setStorm(true)
                world.isThundering = true
            }
            else -> throw ServerOpsFailure.invalid("天气只接受 clear / rain / thunder")
        }
    }
}
