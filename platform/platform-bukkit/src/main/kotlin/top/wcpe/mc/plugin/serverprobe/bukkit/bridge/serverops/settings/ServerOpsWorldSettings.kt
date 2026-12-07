package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.bukkit.Bukkit
import org.bukkit.Difficulty
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 世界级运行设置的读写（难度/PVP/保存/生成/天气/时间）。
 *
 * 视距/模拟距离子域拆在 [ServerOpsWorldDistance]。
 *
 * 游戏规则子域拆在 [ServerOpsWorldGamerules]；设置项与服务器级共用
 * [ServerOpsSettingEntry]——面板按同一张七键表渲染，键集合编译期固定，
 * 必须 data class 化且只定义一次。
 */
internal object ServerOpsWorldSettings {

    /** 一个世界的全部运行设置。 */
    fun list(world: World): List<ServerOpsSettingEntry> =
        worldSettings(world) + ServerOpsWorldGamerules.gamerules(world)

    /** 写入 `world.<编码后的世界>.<项>`；世界名中的点号用 `%2E` 可逆编码。 */
    fun set(parts: List<String>, rawValue: String): SetOutcome {
        val worldName = decodeWorld(parts[1])
        val world = Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.invalid("世界不存在：" + worldName)
        val option = parts[2]
        if (option == "gamerule") return ServerOpsWorldGamerules.setGamerule(parts, world, rawValue)
        applyField(world, option, rawValue)
        // 回读校验：与 server 级同一条理由——回执不能撒谎（真机上 setViewDistance 就改不动）。
        // 强类型化后直接读设置项的 key/value 字段，不再反读 Map 键。
        val key = "world.${encodeWorld(world.name)}.$option"
        val actual = list(world).firstOrNull { it.key == key }?.value
        val effective = actual != null && actual.toString().trim().equals(rawValue.trim(), ignoreCase = true)
        return SetReceipt(
            key = key,
            value = actual ?: rawValue,
            requested = rawValue,
            applied = effective,
            note = if (effective) "" else "已下发但回读仍是 $actual：该内核对已加载世界不热改这一项",
        )
    }

    private fun worldSettings(world: World): List<ServerOpsSettingEntry> {
        val prefix = "world.${encodeWorld(world.name)}."
        /*
         * 世界级视距/模拟距离：与 `server.viewDistance`（那个在 Paper 1.20.1 的 Server
         * 接口上根本没 setter）不同，World 有——所以真正能热改的是这里。
         * `editable` 看反射结果：非 Paper 内核会是 false，而不是一个点了报错的按钮。
         */
        return listOf(
            selectEntry(
                prefix + "difficulty", "难度",
                runCatching { world.difficulty.name }.getOrDefault(""),
                listOf("PEACEFUL", "EASY", "NORMAL", "HARD"),
            ),
            boolEntry(prefix + "pvp", "PVP", runCatching { world.pvp }.getOrDefault(false)),
            boolEntry(prefix + "autoSave", "自动保存", runCatching { world.isAutoSave }.getOrDefault(false)),
            boolEntry(prefix + "keepSpawnInMemory", "出生点常加载", keepSpawn(world)),
            boolEntry(prefix + "allowMonsters", "生成怪物", world.allowMonsters),
            boolEntry(prefix + "allowAnimals", "生成动物", world.allowAnimals),
            selectEntry(prefix + "weather", "天气", weatherOf(world), listOf("clear", "rain", "thunder")),
            numberEntry(prefix + "time", "时间", world.time),
            numberEntry(
                prefix + "viewDistance", "世界视距", numberOr(ServerOpsReflect.callOn(world, "getViewDistance")),
                editable = ServerOpsReflect.supportsOn(world, "setViewDistance", 1),
                hint = "单位：区块；Paper 扩展，立即生效",
            ),
            numberEntry(
                prefix + "simulationDistance", "世界模拟距离", numberOr(ServerOpsReflect.callOn(world, "getSimulationDistance")),
                editable = ServerOpsReflect.supportsOn(world, "setSimulationDistance", 1),
                hint = "单位：区块；Paper 扩展",
            ),
            boolEntry(prefix + "hardcore", "极限模式", runCatching { world.isHardcore }.getOrDefault(false), hint = "开启后玩家死亡不能重生"),
            numberEntry(prefix + "fullTime", "完整时间（不回绕）", world.fullTime, hint = "长期计时的世界总时间；一般用「时间」那项即可"),
        )
    }

    /** 布尔设置项：世界级全部可热改（editable 恒 true）。 */
    private fun boolEntry(key: String, label: String, value: Any?, hint: String = ""): ServerOpsSettingEntry =
        ServerOpsSettingEntry(key = key, label = label, value = value, type = "boolean", editable = true, hint = hint)

    /** 枚举选择设置项。 */
    private fun selectEntry(key: String, label: String, value: Any?, options: List<String>): ServerOpsSettingEntry =
        ServerOpsSettingEntry(key = key, label = label, value = value, type = "select", editable = true, options = options)

    /** 数值设置项；`editable` 按内核能力传入（视距/模拟距离在非 Paper 内核不可编辑）。 */
    private fun numberEntry(
        key: String,
        label: String,
        value: Any?,
        editable: Boolean = true,
        hint: String = "",
    ): ServerOpsSettingEntry =
        ServerOpsSettingEntry(key = key, label = label, value = value, type = "number", editable = editable, hint = hint)

    internal fun encodeWorld(name: String): String = name.replace("%", "%25").replace(".", "%2E")

    internal fun decodeWorld(name: String): String = name.replace("%2E", ".").replace("%25", "%")

    /*
     * 字段写入分派表：设置项 → 写入动作（issue #74 表驱动化）。
     * 每个写入体只做一件事；表只建一次，写入体无状态。
     */
    private val fieldWriters: Map<String, (World, String) -> Unit> = mapOf(
        "difficulty" to { world, rawValue ->
            world.difficulty = runCatching { Difficulty.valueOf(rawValue.uppercase()) }.getOrNull()
                ?: throw ServerOpsFailure.invalid("非法的难度：$rawValue")
        },
        "pvp" to { world, rawValue ->
            world.pvp = requireBool(rawValue, "pvp")
        },
        "autoSave" to { world, rawValue ->
            world.isAutoSave = requireBool(rawValue, "autoSave")
        },
        "keepSpawnInMemory" to { world, rawValue ->
            setKeepSpawn(world, requireBool(rawValue, "keepSpawnInMemory"))
        },
        "allowMonsters" to { world, rawValue ->
            world.setSpawnFlags(requireBool(rawValue, "allowMonsters"), world.allowAnimals)
        },
        "allowAnimals" to { world, rawValue ->
            world.setSpawnFlags(world.allowMonsters, requireBool(rawValue, "allowAnimals"))
        },
        "weather" to { world, rawValue -> applyWeather(world, rawValue) },
        "time" to { world, rawValue -> world.time = parseTime(rawValue) },
        "viewDistance" to { world, rawValue -> ServerOpsWorldDistance.setViewDistance(world, rawValue) },
        "simulationDistance" to { world, rawValue -> ServerOpsWorldDistance.setSimulationDistance(world, rawValue) },
        "hardcore" to { world, rawValue ->
            world.isHardcore = requireBool(rawValue, "hardcore")
        },
        "fullTime" to { world, rawValue -> world.fullTime = parseFullTime(rawValue) },
    )

    private fun applyField(world: World, option: String, rawValue: String) {
        val writer = fieldWriters[option] ?: throw ServerOpsFailure.noKey("未知的世界设置：$option")
        writer(world, rawValue)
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
}
