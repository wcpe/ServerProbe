package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ServerOpsConfigStore
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread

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

    /** `gamerule.set` 回执：实际接受了该规则的世界名单。 */
    data class GameruleSetReceipt(
        val rule: String,
        val value: String,
        val worlds: List<String>,
    )

    /** 设置游戏规则：[worldName] 为空时对所有世界生效。 */
    @Suppress("DEPRECATION") // getGameRuleValue/setGameRuleValue 是跨版本可用的那对 API
    fun setGamerule(worldName: String?, rule: String, value: String): GameruleSetReceipt {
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
        return GameruleSetReceipt(rule = rule, value = value, worlds = changed)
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

    /** `world.update` 回执：应用项清单 + 回读的世界实况。 */
    data class WorldUpdateReceipt(
        val world: String,
        val applied: List<String>,
        val difficulty: String,
        val pvp: Boolean,
        val time: Long,
    )

    /** 调整世界参数（难度/PVP/自动保存/时间/天气）；未给出的项不动。 */
    fun updateWorld(update: WorldUpdate): WorldUpdateReceipt {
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
        return WorldUpdateReceipt(
            world = world.name,
            applied = applied,
            difficulty = runCatching { world.difficulty.name }.getOrDefault(""),
            pvp = runCatching { world.pvp }.getOrDefault(false),
            time = runCatching { world.time }.getOrDefault(0L),
        )
    }

    /** 白名单回执：动作 + 当前开关状态与名单快照。 */
    data class WhitelistReceipt(
        val action: String,
        val enabled: Boolean,
        val players: List<String>,
        val kicked: List<String>,
    )

    /**
     * 白名单开关与增删；[player] 在 enable/disable 时可省略。
     *
     * 全部走 Bukkit 标准 API（`setWhitelist` / `OfflinePlayer.setWhitelisted`），
     * **不拼控制台命令**——玩家名虽经字符集校验，但命令拼接把安全性寄托在
     * 「服务端命令解析永远按预期分词」上，而 API 调用根本不经过字符串解析层。
     */
    fun updateWhitelist(action: String, player: String?): WhitelistReceipt {
        val verb = action.lowercase()
        when (verb) {
            "enable" -> Bukkit.setWhitelist(true)
            "disable" -> Bukkit.setWhitelist(false)
            "add", "remove" -> {
                val name = requirePlayer(player)
                val target = Bukkit.getOfflinePlayer(name)
                target.setWhitelisted(verb == "add")
            }
            else -> throw ServerOpsFailure.invalid("未知白名单动作：" + action)
        }
        val whitelistEnabled = runCatching { Bukkit.hasWhitelist() }.getOrDefault(false)
        val kicked = if (whitelistEnabled && (verb == "enable" || verb == "remove")) {
            kickUnwhitelistedOnlinePlayers()
        } else {
            emptyList()
        }
        return WhitelistReceipt(
            action = action,
            enabled = whitelistEnabled,
            players = runCatching { Bukkit.getWhitelistedPlayers().map { it.name.orEmpty() }.filter { it.isNotEmpty() } }
                .getOrDefault(emptyList()),
            kicked = kicked,
        )
    }

    /*
     * 白名单只拦新登录，不会自动处理已在线连接。启用白名单或移除玩家后必须把
     * 已不再符合条件的在线玩家踢出，否则撤销访问要等玩家自己断线才生效。
     * `enforce-whitelist=false` 时 OP 按原版语义可绕过。该开关在编译期 API 中存在，
     * 老内核可能缺方法；直接调用并用运行期守卫退回严格模式，不为版本差异引入反射。
     */
    private fun kickUnwhitelistedOnlinePlayers(): List<String> {
        val enforceOperators = runCatching { Bukkit.getServer().isWhitelistEnforced }.getOrDefault(true)
        return Bukkit.getOnlinePlayers().mapNotNull { player ->
            val shouldKick = !player.isWhitelisted && (enforceOperators || !player.isOp)
            if (!shouldKick) {
                null
            } else {
                runCatching {
                    player.kickPlayer("你不在服务器白名单中")
                    player.name
                }.getOrNull()
            }
        }
    }

    /** 玩家治理回执。 */
    data class PlayerActionReceipt(
        val player: String,
        val action: String,
        val ok: Boolean,
        val changed: Boolean,
        val note: String,
    )

    /**
     * 玩家治理：kick / op / deop / ban / pardon。
     *
     * ## 为什么不拼控制台命令
     *
     * 旧实现把玩家名直接拼进 `"$verb $name"` / `"ban $name $reason"` 交给控制台分派——
     * 玩家名一旦含空格就参数错位（`op a b` 实际 OP 的是 `a`），reason 以 `-` 开头还会
     * 被重写类插件（EssentialsX 等）解析成 flag。这条路径由面板触发，必须当不可信输入。
     * 标准 API（`BanList.addBan` / `OfflinePlayer.setOp` / `BanList.pardon`）不经过
     * 字符串解析层，从根上消除注入面；玩家名仍按官方字符集白名单校验，
     * 因为名字本身也可能携带面板显示层的注入字符。
     */
    fun playerAction(action: String, player: String, reason: String): PlayerActionReceipt {
        val verb = action.lowercase()
        if (verb !in PLAYER_ACTIONS) throw ServerOpsFailure.invalid("未知玩家动作：" + action)
        val name = requirePlayer(player)
        when (verb) {
            "kick" -> {
                val online = Bukkit.getPlayerExact(name)
                    ?: throw ServerOpsFailure("COMMAND_FAILED", "目标不在线：$name")
                online.kickPlayer(reason.ifBlank { "已被管理员请出服务器" })
            }
            "op", "deop" -> {
                val target = Bukkit.getOfflinePlayer(name)
                target.setOp(verb == "op")
            }
            "ban" -> banPlayer(name, reason)?.let { return it }
            "pardon" -> pardonPlayer(name)
        }
        return PlayerActionReceipt(player = name, action = verb, ok = true, changed = true, note = "")
    }

    private fun targetWorlds(worldName: String?): List<World> {
        if (worldName.isNullOrBlank()) return Bukkit.getWorlds()
        val world = Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.invalid("世界不存在：" + worldName)
        return listOf(world)
    }

    /**
     * 玩家名按官方字符集白名单校验（`[A-Za-z0-9_]`、最长 16）。
     *
     * 名字会出现在面板展示与日志里，即使不再拼命令，也要拒绝携带
     * 空白/控制字符/HTML 特殊字符的输入——按字符集白名单比逐个拉黑更稳。
     * 离线/盗版服允许的非官方名字不在支持范围内：管理动作以在线精确名为准。
     */
    private fun requirePlayer(player: String?): String {
        val name = player?.trim().orEmpty()
        if (name.isEmpty()) throw ServerOpsFailure.invalid("该动作需要参数 player")
        if (name.length > 16 || !name.matches(Regex("[A-Za-z0-9_]+"))) {
            throw ServerOpsFailure.invalid("玩家名只接受 ASCII 字母/数字/下划线（最长 16）：$name")
        }
        return name
    }

    private fun banPlayer(name: String, reason: String): PlayerActionReceipt? {
        val banList = Bukkit.getBanList<org.bukkit.BanList<Any>>(org.bukkit.BanList.Type.NAME)
        val useProfileApi = runCatching { banList is org.bukkit.ban.ProfileBanList }.getOrDefault(false)
        val profile = if (useProfileApi) banProfile(name) else null
        val existing = if (useProfileApi && banList is org.bukkit.ban.ProfileBanList && profile != null) {
            banList.getBanEntry(profile)
        } else {
            banList.getBanEntry(name)
        }
        val activeExistingBan = existing?.let { entry ->
            val expires = entry.expiration
            expires == null || expires.time > System.currentTimeMillis()
        } == true
        if (activeExistingBan) {
            return PlayerActionReceipt(name, "ban", ok = true, changed = false, note = "已有有效封禁，未覆盖原到期时间")
        }
        val effectiveReason = reason.ifBlank { "已被管理员封禁" }
        if (useProfileApi && banList is org.bukkit.ban.ProfileBanList && profile != null) {
            banList.addBan(profile, effectiveReason, null as java.util.Date?, null)
        } else {
            banList.addBan(name, effectiveReason, null as java.util.Date?, null)
        }
        runCatching { Bukkit.getPlayerExact(name)?.kickPlayer(effectiveReason) }
        return null
    }

    private fun pardonPlayer(name: String) {
        val banList = Bukkit.getBanList<org.bukkit.BanList<Any>>(org.bukkit.BanList.Type.NAME)
        val useProfileApi = runCatching { banList is org.bukkit.ban.ProfileBanList }.getOrDefault(false)
        val profile = if (useProfileApi) banProfile(name) else null
        val banned = if (useProfileApi && banList is org.bukkit.ban.ProfileBanList && profile != null) {
            banList.isBanned(profile)
        } else {
            banList.isBanned(name)
        }
        if (!banned) throw ServerOpsFailure("COMMAND_FAILED", "该玩家未被封禁：$name")
        if (useProfileApi && banList is org.bukkit.ban.ProfileBanList && profile != null) {
            banList.pardon(profile)
        } else {
            banList.pardon(name)
        }
    }

    /*
     * Paper 1.20 的封禁列表运行态键是 PlayerProfile；把 String 传给泛型重载会在桥接方法里
     * ClassCastException。统一经标准 Bukkit 档案对象写入，既不走 Paper 专有 API，也不碰字符串命令。
     */
    private fun banProfile(name: String): org.bukkit.profile.PlayerProfile {
        val offline = Bukkit.getOfflinePlayer(name)
        return Bukkit.createPlayerProfile(offline.uniqueId, offline.name ?: name)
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
