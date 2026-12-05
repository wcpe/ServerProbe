package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.bukkit.Bukkit
import org.bukkit.GameMode
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 运行中设置的读写（全部走 Bukkit/Paper API，改完立即生效）。
 *
 * ## 和配置文件那条路的区别
 *
 * `server.properties` / `spigot.yml` 里的值只在**启动时**读一次，改文件要重启；
 * 这里列的是服务端实例当前**内存里正在生效**的值，能改的改完立刻变。
 * 世界级设置拆到 [ServerOpsWorldSettings]（那边方法多，放一起会超对象函数上限）。
 *
 * ## 可编辑性怎么判
 *
 * 每条设置自带 `editable`：Paper 有对应 setter 才是 true；没有 setter 的
 * （如 `idle-timeout`）只能读、标「需要重启/不支持」，不会给一个点了才报错的按钮。
 */
internal object ServerOpsRuntimeSettings {

    /** 一条运行中设置。 */
    private data class Setting(
        val key: String,
        val label: String,
        val value: Any?,
        val type: String,
        val editable: Boolean,
        val hint: String = "",
        val options: List<String> = emptyList(),
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "key" to key,
            "label" to label,
            "value" to value,
            "type" to type,
            "editable" to editable,
            "hint" to hint,
            "options" to options,
        )
    }

    /** 列出全部运行中设置（服务器级 + 每个世界 + 游戏规则）。 */
    fun list(): Map<String, Any?> {
        val worlds = Bukkit.getWorlds().map { world ->
            linkedMapOf("world" to world.name, "settings" to ServerOpsWorldSettings.list(world))
        }
        return linkedMapOf(
            "server" to serverSettings(),
            "worlds" to worlds,
            "collectedAt" to System.currentTimeMillis(),
        )
    }

    /** 写入一条运行中设置；返回回执（含实际生效值）。 */
    fun set(key: String, rawValue: String): Map<String, Any?> {
        val parts = key.split('.').map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            key.startsWith("server.") && parts.size == 2 -> setServer(parts[1], rawValue)
            key.startsWith("world.") && parts.size >= 3 -> ServerOpsWorldSettings.set(parts, rawValue)
            else -> throw ServerOpsFailure.noKey("未知的运行设置键：$key")
        }
    }

    private fun serverSettings(): List<Map<String, Any?>> {
        val server = Bukkit.getServer()
        return listOf(
            Setting("server.motd", "MOTD", runCatching { server.motd }.getOrDefault(""), "string",
                ServerOpsReflect.supports("setMotd", 1), "服务器列表里显示的一行简介"),
            Setting("server.maxPlayers", "最大人数", runCatching { server.maxPlayers }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setMaxPlayers", 1)),
            Setting("server.viewDistance", "视距", runCatching { server.viewDistance }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setViewDistance", 1), "单位：区块"),
            Setting("server.simulationDistance", "模拟距离", numberOr(ServerOpsReflect.call("getSimulationDistance")), "number",
                ServerOpsReflect.supports("setSimulationDistance", 1), "单位：区块；Paper 专有"),
            Setting("server.whitelist", "白名单", runCatching { server.hasWhitelist() }.getOrDefault(false), "boolean", true),
            Setting("server.defaultGamemode", "默认游戏模式", runCatching { server.defaultGameMode.name }.getOrDefault(""), "select",
                true, options = listOf("SURVIVAL", "CREATIVE", "ADVENTURE", "SPECTATOR")),
            Setting("server.idleTimeout", "挂机踢出（分）", numberOr(ServerOpsReflect.call("getIdleTimeout")), "number",
                ServerOpsReflect.supports("setIdleTimeout", 1), "0 = 不踢；Bukkit 标准接口，运行期可改"),
            Setting("server.spawnRadius", "出生点保护半径", runCatching { Bukkit.getSpawnRadius() }.getOrDefault(-1), "number",
                true, "单位：方块；Bukkit 静态方法 Bukkit.setSpawnRadius，非 Server 实例方法"),
            Setting("server.connectionThrottle", "连接限流（毫秒）", numberOr(ServerOpsReflect.call("getConnectionThrottle")), "number",
                ServerOpsReflect.supports("setConnectionThrottle", 1), "同一 IP 两次连接的最小间隔；-1 = 不限"),
            Setting("server.allowNether", "允许下界", runCatching { server.allowNether }.getOrDefault(false), "boolean", false),
            Setting("server.allowEnd", "允许末地", runCatching { server.allowEnd }.getOrDefault(false), "boolean", false),
            Setting("server.onlineMode", "正版验证", runCatching { server.onlineMode }.getOrDefault(false), "boolean", false,
                "仅启动参数；运行中不可改"),
            Setting("server.port", "端口", runCatching { server.port }.getOrDefault(-1), "number", false),
            Setting("server.ip", "绑定地址", runCatching { server.ip }.getOrDefault(""), "string", false),
        ).map { it.toMap() }
    }

    private fun setServer(name: String, rawValue: String): Map<String, Any?> {
        val applied: Any? = when (name) {
            "motd" -> callString("setMotd", rawValue)
            "maxPlayers" -> callInt("setMaxPlayers", rawValue)
            "viewDistance" -> callInt("setViewDistance", rawValue)
            "simulationDistance" -> callInt("setSimulationDistance", rawValue)
            "whitelist" -> applyWhitelist(rawValue)
            "defaultGamemode" -> applyDefaultGamemode(rawValue)
            "idleTimeout" -> callInt("setIdleTimeout", rawValue)
            "spawnRadius" -> applySpawnRadius(rawValue)
            "connectionThrottle" -> callInt("setConnectionThrottle", rawValue)
            else -> throw ServerOpsFailure("SETTING_NOT_EDITABLE", "运行中不可改：server.$name")
        }
        /*
         * 回读校验：**回执不能撒谎**。
         *
         * 真机踩到过：`Bukkit.setSpawnRadius(20)` 不报错、调用也返回了，但下一拍
         * `settings.runtime` 读回来还是 16——因为那个值要重新加载才生效。
         * 只回 `applied: true` 会让面板显示成功、实际没变，比报错还坑。
         * 所以这里改完立即回读一次，不一致就如实报 applied=false + 实际值。
         */
        val actual = serverSettings().firstOrNull { it["key"] == "server.$name" }?.get("value")
        val effective = actual != null && matches(actual, applied)
        return linkedMapOf(
            "key" to "server.$name",
            "value" to (actual ?: applied ?: rawValue),
            "requested" to applied,
            "applied" to effective,
            "note" to if (effective) "" else "已下发但回读仍是 $actual：该值需要重启才生效（或该内核不支持热改）",
        )
    }

    /** 回读值与请求值是否一致（按字符串比较，避开 Int/Boolean/Long 类型差异）。 */
    private fun matches(actual: Any?, expected: Any?): Boolean {
        if (actual == null || expected == null) return actual == expected
        return actual.toString().trim().equals(expected.toString().trim(), ignoreCase = true)
    }

    /** 出生点保护半径：`Bukkit.setSpawnRadius` 是**静态**方法，走不了 Server 实例反射。 */
    private fun applySpawnRadius(rawValue: String): Any {
        val value = rawValue.trim().toIntOrNull() ?: throw ServerOpsFailure.invalid("spawnRadius 需要整数，收到：$rawValue")
        if (value < 0) throw ServerOpsFailure.invalid("spawnRadius 不能为负")
        Bukkit.setSpawnRadius(value)
        return value
    }

    private fun applyWhitelist(rawValue: String): Any {
        Bukkit.setWhitelist(rawValue.toBooleanStrictOrNull() ?: throw ServerOpsFailure.invalid("whitelist 需要 true/false"))
        return rawValue
    }

    private fun applyDefaultGamemode(rawValue: String): Any {
        val mode = runCatching { GameMode.valueOf(rawValue.uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的游戏模式：$rawValue")
        Bukkit.setDefaultGameMode(mode)
        return mode.name
    }

    private fun callString(method: String, value: String): Any? {
        requireSetter(method)
        ServerOpsReflect.call(method, value)
        return value
    }

    private fun callInt(method: String, raw: String): Any? {
        val value = raw.toIntOrNull() ?: throw ServerOpsFailure.invalid("$method 需要整数，收到：$raw")
        requireSetter(method)
        ServerOpsReflect.call(method, value)
        /*
         * 不回传方法的返回值：setter 是 void，反射层把 void 包装成 `true`，
         * 直接当结果返回会让调用方看到 `"value": true`（真机上就是这么发现的）。
         * 回传我们请求的值，实际是否生效由下一拍 `settings.runtime` 回读判定。
         */
        return value
    }

    private fun requireSetter(method: String) {
        if (!ServerOpsReflect.supports(method, 1)) {
            throw ServerOpsFailure.unsupported("当前服务端不支持 $method（非 Paper？）")
        }
    }

    private fun numberOr(value: Any?): Int = (value as? Number)?.toInt() ?: -1
}
