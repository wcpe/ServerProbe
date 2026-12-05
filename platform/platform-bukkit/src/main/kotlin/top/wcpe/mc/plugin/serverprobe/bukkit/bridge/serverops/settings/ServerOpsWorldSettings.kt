package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsRules

/** 世界级运行设置的读写（难度/PVP/保存/生成/天气/时间/游戏规则）。 */
internal object ServerOpsWorldSettings {

    /** 一个世界的全部运行设置。 */
    fun list(world: World): List<Map<String, Any?>> = worldSettings(world) + gamerules(world)

    /** 写入 `world.<编码后的世界>.<项>`；世界名中的点号用 `%2E` 可逆编码。 */
    fun set(parts: List<String>, rawValue: String): Map<String, Any?> {
        val worldName = decodeWorld(parts[1])
        val world = Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.invalid("世界不存在：" + worldName)
        val option = parts[2]
        if (option == "gamerule") return setGamerule(parts, world, rawValue)
        applyField(world, option, rawValue)
        // 回读校验：与 server 级同一条理由——回执不能撒谎（真机上 setViewDistance 就改不动）。
        val key = "world.${encodeWorld(world.name)}.$option"
        val actual = list(world).firstOrNull { it["key"] == key }?.get("value")
        val effective = actual != null && actual.toString().trim().equals(rawValue.trim(), ignoreCase = true)
        return linkedMapOf(
            "key" to key,
            "value" to (actual ?: rawValue),
            "requested" to rawValue,
            "applied" to effective,
            "note" to if (effective) "" else "已下发但回读仍是 $actual：该内核对已加载世界不热改这一项",
        )
    }

    private fun worldSettings(world: World): List<Map<String, Any?>> = listOf(
        entry("world.${encodeWorld(world.name)}.difficulty", "难度", runCatching { world.difficulty.name }.getOrDefault(""), "select",
            listOf("PEACEFUL", "EASY", "NORMAL", "HARD")),
        entry("world.${encodeWorld(world.name)}.pvp", "PVP", runCatching { world.pvp }.getOrDefault(false), "boolean"),
        entry("world.${encodeWorld(world.name)}.autoSave", "自动保存", runCatching { world.isAutoSave }.getOrDefault(false), "boolean"),
        entry("world.${encodeWorld(world.name)}.keepSpawnInMemory", "出生点常加载", keepSpawn(world), "boolean"),
        entry("world.${encodeWorld(world.name)}.allowMonsters", "生成怪物", world.allowMonsters, "boolean"),
        entry("world.${encodeWorld(world.name)}.allowAnimals", "生成动物", world.allowAnimals, "boolean"),
        entry("world.${encodeWorld(world.name)}.weather", "天气", weatherOf(world), "select", listOf("clear", "rain", "thunder")),
        entry("world.${encodeWorld(world.name)}.time", "时间", world.time, "number"),
        /*
         * 世界级视距/模拟距离：与 `server.viewDistance`（那个在 Paper 1.20.1 的 Server
         * 接口上根本没 setter）不同，World 有——所以真正能热改的是这里。
         * `editable` 看反射结果：非 Paper 内核会是 false，而不是一个点了报错的按钮。
         */
        entry("world.${encodeWorld(world.name)}.viewDistance", "世界视距", numberOr(ServerOpsReflect.callOn(world, "getViewDistance")), "number",
            editable = ServerOpsReflect.supportsOn(world, "setViewDistance", 1), hint = "单位：区块；Paper 扩展，立即生效"),
        entry("world.${encodeWorld(world.name)}.simulationDistance", "世界模拟距离", numberOr(ServerOpsReflect.callOn(world, "getSimulationDistance")), "number",
            editable = ServerOpsReflect.supportsOn(world, "setSimulationDistance", 1), hint = "单位：区块；Paper 扩展"),
        entry("world.${encodeWorld(world.name)}.hardcore", "极限模式", runCatching { world.isHardcore }.getOrDefault(false), "boolean",
            hint = "开启后玩家死亡不能重生"),
        entry("world.${encodeWorld(world.name)}.fullTime", "完整时间（不回绕）", world.fullTime, "number",
            hint = "长期计时的世界总时间；一般用「时间」那项即可"),
    )

    private fun gamerules(world: World): List<Map<String, Any?>> = ServerOpsRules.NAMES.mapNotNull { rule ->
        val value = runCatching { world.getGameRuleValue(rule) }.getOrNull()
        if (value.isNullOrBlank()) null else linkedMapOf(
            "key" to "world.${encodeWorld(world.name)}.gamerule.$rule",
            "label" to rule,
            "value" to value,
            "type" to "string",
            "editable" to true,
            "hint" to "",
            "options" to emptyList<String>(),
        )
    }

    internal fun encodeWorld(name: String): String = name.replace("%", "%25").replace(".", "%2E")

    internal fun decodeWorld(name: String): String = name.replace("%2E", ".").replace("%25", "%")

    private fun entry(
        key: String,
        label: String,
        value: Any?,
        type: String,
        options: List<String> = emptyList(),
        editable: Boolean = true,
        hint: String = "",
    ): Map<String, Any?> = linkedMapOf(
        "key" to key,
        "label" to label,
        "value" to value,
        "type" to type,
        "editable" to editable,
        "hint" to hint,
        "options" to options,
    )

    private fun applyField(world: World, option: String, rawValue: String) {
        when (option) {
            "difficulty" -> world.difficulty = runCatching { Difficulty.valueOf(rawValue.uppercase()) }.getOrNull()
                ?: throw ServerOpsFailure.invalid("非法的难度：$rawValue")
            "pvp" -> world.pvp = requireBool(rawValue, option)
            "autoSave" -> world.isAutoSave = requireBool(rawValue, option)
            "keepSpawnInMemory" -> setKeepSpawn(world, requireBool(rawValue, option))
            "allowMonsters" -> world.setSpawnFlags(requireBool(rawValue, option), world.allowAnimals)
            "allowAnimals" -> world.setSpawnFlags(world.allowMonsters, requireBool(rawValue, option))
            "weather" -> applyWeather(world, rawValue)
            "time" -> world.time = parseTime(rawValue)
            "viewDistance" -> setViewDistance(world, rawValue)
            "simulationDistance" -> setSimulationDistance(world, rawValue)
            "hardcore" -> world.isHardcore = requireBool(rawValue, option)
            "fullTime" -> world.fullTime = parseFullTime(rawValue)
            else -> throw ServerOpsFailure.noKey("未知的世界设置：$option")
        }
    }

    @Suppress("DEPRECATION")
    private fun setGamerule(parts: List<String>, world: World, rawValue: String): Map<String, Any?> {
        if (parts.size < 4) throw ServerOpsFailure.invalid("游戏规则键格式：world.<世界>.gamerule.<规则>")
        val rule = parts[3]
        val supported = runCatching { world.getGameRuleValue(rule) }.getOrNull() != null
        val ok = supported && runCatching { world.setGameRuleValue(rule, rawValue) }.getOrDefault(false)
        if (!ok) {
            throw if (supported) {
                ServerOpsFailure("COMMAND_FAILED", "设置游戏规则失败：$rule")
            } else {
                ServerOpsFailure.unsupported("这个世界不支持游戏规则：$rule")
            }
        }
        return linkedMapOf("key" to parts.joinToString("."), "value" to rawValue, "applied" to true)
    }

    @Suppress("DEPRECATION")
    private fun keepSpawn(world: World): Boolean = runCatching { world.keepSpawnInMemory }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun setKeepSpawn(world: World, value: Boolean) {
        runCatching { world.keepSpawnInMemory = value }
    }

    private fun numberOr(value: Any?): Int = (value as? Number)?.toInt() ?: -1

    private fun requireBool(raw: String, name: String): Boolean =
        raw.toBooleanStrictOrNull() ?: throw ServerOpsFailure.invalid("$name 需要 true/false")

    private fun weatherOf(world: World): String = when {
        world.isThundering -> "thunder"
        world.hasStorm() -> "rain"
        else -> "clear"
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

    private fun parseTime(raw: String): Long {
        val aliases = mapOf("day" to 1000L, "noon" to 6000L, "night" to 13000L, "midnight" to 18000L)
        val text = raw.trim().lowercase()
        aliases[text]?.let { return it }
        val value = text.toLongOrNull() ?: throw ServerOpsFailure.invalid("时间只接受 0..24000 或 day/noon/night/midnight")
        if (value !in 0L..24000L) throw ServerOpsFailure.invalid("时间必须在 0..24000")
        return value
    }

    /** 完整时间：正数、不设上限（世界总刻数，`fullTime` 不会回绕）。 */
    private fun parseFullTime(raw: String): Long {
        val value = raw.trim().toLongOrNull()
            ?: throw ServerOpsFailure.invalid("完整时间需要整数（世界总刻数）")
        if (value < 0L) throw ServerOpsFailure.invalid("完整时间不能为负")
        return value
    }

    /** 世界视距：反射调 Paper 扩展的 setViewDistance，不支持就报可读原因。 */
    private fun setViewDistance(world: World, raw: String) {
        val value = raw.toIntOrNull() ?: throw ServerOpsFailure.invalid("视距需要整数")
        if (value < 2 || value > 32) throw ServerOpsFailure.invalid("视距必须在 2..32 之间")
        applyViewDistance(world, value)
    }

    /**
     * `world.viewdistance` 动作入口：按世界名直接设置视距（2..32，Paper 扩展）。
     *
     * 与 `setting.set` 的 `world.<名>.viewDistance` 路径的区别：那条路径走键值对通用分发，
     * 这条是面板「一键调视距」的专用动作。回执带**回读校验**——实测 Paper 1.20.1 上
     * 调了 setter 后 getViewDistance() 仍可能返回启动配置里的值（世界级覆盖与 server 级
     * 默认在有玩家时不同步），不回读会让面板看不出「到底改成了没」。
     */
    fun setViewDistanceAction(worldName: String, distance: Int): Map<String, Any?> {
        if (distance < 2 || distance > 32) throw ServerOpsFailure.invalid("视距必须在 2..32 之间")
        val world = Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.noKey("世界 $worldName 不存在")
        return ServerOpsMainThread.call("修改世界视距") {
            applyViewDistance(world, distance)
            val actual = ServerOpsReflect.callOn(world, "getViewDistance") as? Int
            val effective = actual == distance
            linkedMapOf<String, Any?>(
                "world" to world.name,
                "requested" to distance,
                "viewDistance" to (actual ?: distance),
                "applied" to effective,
                "note" to if (effective) {
                    "已生效；新建/重连的玩家按新视距下发"
                } else {
                    "已下发但回读仍是 $actual：该内核对已加载世界不热改视距，请改 paper.yml 的 view-distance 后重启实例"
                },
            )
        }
    }

    /** 反射下发视距；不支持时抛可读原因。 */
    private fun applyViewDistance(world: World, value: Int) {
        if (!ServerOpsReflect.supportsOn(world, "setViewDistance", 1)) {
            throw ServerOpsFailure.unsupported("当前服务端不支持 World#setViewDistance（非 Paper 内核）")
        }
        ServerOpsReflect.callOn(world, "setViewDistance", value)
    }

    /** 世界模拟距离：同上，Paper 扩展。 */
    private fun setSimulationDistance(world: World, raw: String) {
        val value = raw.toIntOrNull() ?: throw ServerOpsFailure.invalid("模拟距离需要整数")
        if (value < 2 || value > 32) throw ServerOpsFailure.invalid("模拟距离必须在 2..32 之间")
        if (!ServerOpsReflect.supportsOn(world, "setSimulationDistance", 1)) {
            throw ServerOpsFailure.unsupported("当前服务端不支持 World#setSimulationDistance（非 Paper 内核）")
        }
        ServerOpsReflect.callOn(world, "setSimulationDistance", value)
    }
}
