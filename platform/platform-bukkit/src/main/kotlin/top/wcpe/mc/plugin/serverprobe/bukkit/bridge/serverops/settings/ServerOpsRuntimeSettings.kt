package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.bukkit.Bukkit
import org.bukkit.GameMode
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl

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
 *
 * ## 返回载体
 *
 * 全部回执为 data class（键集合编译期固定）；编码由 `ServerOpsJson` 的显式 writer
 * 逐字段展开成字面键 Map，不经过 `Configuration` 的路径语义与对象反射。
 */
internal object ServerOpsRuntimeSettings {

    /** 设置清单的总回执：服务器级 + 每个世界的设置项 + 采集时间戳。 */
    data class RuntimeSettingsReport(
        val server: List<ServerOpsSettingEntry>,
        val worlds: List<WorldSettingsGroup>,
        val collectedAt: Long,
    )

    /** 一个世界的设置项分组（避免与 [ServerOpsWorldSettings] 对象撞名）。 */
    data class WorldSettingsGroup(
        val world: String,
        val settings: List<ServerOpsSettingEntry>,
    )

    /*
     * `setting.set` 的写入回执类型（SetOutcome/SetReceipt/GameruleReceipt）已迁到
     * 同包并列文件 ServerOpsSettingOutcome.kt——它们是 settings 域的共享写入契约，
     * WorldSettings 与面板消费方都依赖；嵌在本 object 内会让 WorldSettings 反向引用本类，
     * 形成域内双向耦合。
     */

    /** 列出全部运行中设置（服务器级 + 每个世界 + 游戏规则）。 */
    fun list(): RuntimeSettingsReport {
        val worlds = Bukkit.getWorlds().map { world ->
            WorldSettingsGroup(world = world.name, settings = ServerOpsWorldSettings.list(world))
        }
        return RuntimeSettingsReport(
            server = serverSettings(),
            worlds = worlds,
            collectedAt = System.currentTimeMillis(),
        )
    }

    /** 写入一条运行中设置；返回回执（普通设置含实际生效值；游戏规则只有三键形状）。 */
    fun set(key: String, rawValue: String): SetOutcome {
        val parts = key.split('.').map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            key.startsWith("server.") && parts.size == 2 -> setServer(parts[1], rawValue)
            key.startsWith("world.") && parts.size >= 3 -> ServerOpsWorldSettings.set(parts, rawValue)
            else -> throw ServerOpsFailure.noKey("未知的运行设置键：$key")
        }
    }

    private fun serverSettings(): List<ServerOpsSettingEntry> {
        val server = Bukkit.getServer()
        return listOf(
            ServerOpsSettingEntry("server.motd", "MOTD", runCatching { server.motd }.getOrDefault(""), "string",
                ServerOpsReflect.supports("setMotd", 1), "服务器列表里显示的一行简介"),
            ServerOpsSettingEntry("server.maxPlayers", "最大人数", runCatching { server.maxPlayers }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setMaxPlayers", 1)),
            ServerOpsSettingEntry("server.viewDistance", "视距", runCatching { server.viewDistance }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setViewDistance", 1), "单位：区块"),
            ServerOpsSettingEntry("server.simulationDistance", "模拟距离", runCatching { server.simulationDistance }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setSimulationDistance", 1), "单位：区块；Paper 专有"),
            ServerOpsSettingEntry("server.whitelist", "白名单", runCatching { server.hasWhitelist() }.getOrDefault(false), "boolean", true),
            ServerOpsSettingEntry("server.defaultGamemode", "默认游戏模式",
                runCatching { server.defaultGameMode.name }.getOrDefault(""), "select",
                true, options = listOf("SURVIVAL", "CREATIVE", "ADVENTURE", "SPECTATOR")),
            ServerOpsSettingEntry("server.idleTimeout", "挂机踢出（分）", runCatching { server.idleTimeout }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setIdleTimeout", 1), "0 = 不踢；Bukkit 标准接口，运行期可改"),
            ServerOpsSettingEntry("server.spawnRadius", "出生点保护半径", runCatching { Bukkit.getSpawnRadius() }.getOrDefault(-1), "number",
                true, "单位：方块；Bukkit 静态方法 Bukkit.setSpawnRadius，非 Server 实例方法"),
            ServerOpsSettingEntry("server.connectionThrottle", "连接限流（毫秒）",
                runCatching { server.connectionThrottle.toInt() }.getOrDefault(-1), "number",
                ServerOpsReflect.supports("setConnectionThrottle", 1), "同一 IP 两次连接的最小间隔；-1 = 不限"),
            ServerOpsSettingEntry("server.allowNether", "允许下界", runCatching { server.allowNether }.getOrDefault(false), "boolean", false),
            ServerOpsSettingEntry("server.allowEnd", "允许末地", runCatching { server.allowEnd }.getOrDefault(false), "boolean", false),
            ServerOpsSettingEntry("server.onlineMode", "正版验证", runCatching { server.onlineMode }.getOrDefault(false), "boolean", false,
                "仅启动参数；运行中不可改"),
            ServerOpsSettingEntry("server.port", "端口", runCatching { server.port }.getOrDefault(-1), "number", false),
            ServerOpsSettingEntry("server.ip", "绑定地址", runCatching { server.ip }.getOrDefault(""), "string", false),
        )
    }

    private fun setServer(name: String, rawValue: String): SetReceipt {
        val applied: Any = when (name) {
            "motd" -> applyDirect("setMotd") { server -> server.motd = rawValue; rawValue }
            "maxPlayers" -> applyIntDirect("setMaxPlayers", rawValue) { server, value -> server.maxPlayers = value }
            "viewDistance" -> callInt("setViewDistance", rawValue)
            "simulationDistance" -> callInt("setSimulationDistance", rawValue)
            "whitelist" -> applyWhitelist(rawValue)
            "defaultGamemode" -> applyDefaultGamemode(rawValue)
            "idleTimeout" -> applyIntDirect("setIdleTimeout", rawValue) { server, value -> server.idleTimeout = value }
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
         * 强类型化后回读直接作用在 data class 字段上（`it.key`/`it.value`），
         * 不再是「写完再当 JSON 读回来」的 Map 键反读。
         */
        val actual = serverSettings().firstOrNull { it.key == "server.$name" }?.value
        val effective = actual != null && matches(actual, applied)
        return SetReceipt(
            key = "server.$name",
            value = actual ?: applied,
            requested = applied,
            applied = effective,
            note = if (effective) "" else "已下发但回读仍是 $actual：该值需要重启才生效（或该内核不支持热改）",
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
        val enabled = rawValue.toBooleanStrictOrNull() ?: throw ServerOpsFailure.invalid("whitelist 需要 true/false")
        Bukkit.setWhitelist(enabled)
        // 与白名单动作同等语义：开启必须当场清退已在线的名单外非 OP 玩家，
        // 否则撤销访问要等玩家自己断线才生效（OP 保有访问资格，不误踢）。
        if (enabled) {
            ServerOpsControl.kickUnwhitelistedOnlinePlayers()
        }
        return rawValue
    }

    private fun applyDefaultGamemode(rawValue: String): Any {
        val mode = runCatching { GameMode.valueOf(rawValue.uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的游戏模式：$rawValue")
        Bukkit.setDefaultGameMode(mode)
        return mode.name
    }

    /*
     * 编译期可见的 setter（setMotd/setMaxPlayers/setIdleTimeout 在 universal 接口上就有）
     * 必须直接静态调用，不为它们走反射。老内核缺实现时抛出的是链接期错误
     * （NoSuchMethodError/AbstractMethodError），统一映射为可读的 UNSUPPORTED。
     */
    private fun applyDirect(method: String, block: (org.bukkit.Server) -> Any): Any =
        runCatching { block(Bukkit.getServer()) }.getOrElse { throw asUnsupported(method, it) }

    private fun applyIntDirect(method: String, raw: String, block: (org.bukkit.Server, Int) -> Unit): Any {
        val value = raw.toIntOrNull() ?: throw ServerOpsFailure.invalid("$method 需要整数，收到：$raw")
        applyDirect(method) { server -> block(server, value); value }
        return value
    }

    private fun asUnsupported(method: String, error: Throwable): ServerOpsFailure =
        if (error is NoSuchMethodError || error is AbstractMethodError) {
            ServerOpsFailure.unsupported("当前服务端不支持 $method（内核版本过旧）")
        } else {
            ServerOpsFailure("COMMAND_FAILED", "$method 执行失败：" + (error.message ?: error.javaClass.simpleName))
        }

    /*
     * setViewDistance/setSimulationDistance/setConnectionThrottle 三个 setter 在编译期 universal
     * 接口上不存在（get 有、set 无，属真正的版本/API 差异），反射调用是唯一表达——保留走
     * ServerOpsReflect 的缓存反射边界。
     */
    private fun callInt(method: String, raw: String): Any {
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
}
