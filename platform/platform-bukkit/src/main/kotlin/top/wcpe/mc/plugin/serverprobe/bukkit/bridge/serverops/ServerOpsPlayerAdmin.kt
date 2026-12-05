package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import taboolib.platform.Folia
import java.lang.reflect.Method
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 在线玩家管理：治疗/喂食/清背包/改模式/飞行/无敌/传送/私聊/发物品/经验/血量/速度。
 *
 * 形状统一为 `player + action + value`，面板做成「选玩家 → 选操作 → 填值 → 执行」。
 * 只操作**在线**玩家；踢/封/OP 仍走 `player.action`。
 */
internal object ServerOpsPlayerAdmin {

    /** 执行一条玩家管理动作。 */
    fun admin(action: String, playerName: String, value: String): Map<String, Any?> {
        val player = Bukkit.getPlayerExact(playerName)
            ?: throw ServerOpsFailure.noKey(playerName + " 不在本服在线")
        val verb = action.trim().lowercase()
        if (!applyState(player, verb, value) && !applyAction(player, verb, value)) {
            throw ServerOpsFailure.invalid("未知玩家管理动作：$action")
        }
        return linkedMapOf("player" to player.name, "action" to verb, "value" to value, "ok" to true)
    }

    /** 状态类（生命/饥饿/模式/飞行/无敌/背包）。命中返回 true。 */
    private fun applyState(player: Player, verb: String, value: String): Boolean {
        when (verb) {
            "heal" -> player.health = maxHealth(player)
            "feed" -> {
                player.foodLevel = 20
                player.saturation = 20f
            }
            "kill" -> player.damage(1000.0)
            "clear" -> clearInventory(player)
            "gamemode" -> player.gameMode = gameMode(value)
            "fly" -> setFly(player, boolOf(value, "fly"))
            "god" -> player.isInvulnerable = boolOf(value, "god")
            "health" -> player.health = doubleOf(value, "health").coerceIn(0.0, maxHealth(player))
            "food" -> player.foodLevel = intOf(value, "food").coerceIn(0, 20)
            else -> return false
        }
        return true
    }

    /** 动作类（传送/私聊/发物品/经验/速度）。命中返回 true。 */
    private fun applyAction(player: Player, verb: String, value: String): Boolean {
        when (verb) {
            "teleport" -> teleport(player, value)
            "message" -> player.sendMessage(value.ifBlank { "（空消息）" })
            "give" -> give(player, value)
            "exp" -> player.giveExpLevels(intOf(value, "exp"))
            "walkspeed" -> player.walkSpeed = floatOf(value, "walkspeed").coerceIn(0f, 1f)
            "flyspeed" -> player.flySpeed = floatOf(value, "flyspeed").coerceIn(0f, 1f)
            /*
             * 玩家级时间/天气：只改**这个人客户端上看到的**时间与天气，不影响世界、不影响别人。
             * 运维场景：给某个玩家单独拍一张「白天截图」、或给卡在雨里的玩家调一下心情。
             * 传 reset 清掉个人覆盖，回到跟世界同步。
             */
            "playertime" -> {
                if (value.trim().equals("reset", ignoreCase = true)) player.resetPlayerTime()
                else player.setPlayerTime(parseTimeLike(value), false)
            }
            "playerweather" -> {
                when (value.trim().lowercase()) {
                    "reset" -> player.resetPlayerWeather()
                    "clear" -> player.setPlayerWeather(org.bukkit.WeatherType.CLEAR)
                    "rain", "storm" -> player.setPlayerWeather(org.bukkit.WeatherType.DOWNFALL)
                    else -> throw ServerOpsFailure.invalid("playerweather 只接受 clear / rain / reset")
                }
            }
            else -> return false
        }
        return true
    }

    /** 玩家级时间：接受 0..24000 或 day/noon/night/midnight。 */
    private fun parseTimeLike(raw: String): Long {
        val text = raw.trim().lowercase()
        val aliases = mapOf("day" to 1000L, "noon" to 6000L, "night" to 13000L, "midnight" to 18000L)
        aliases[text]?.let { return it }
        val value = text.toLongOrNull() ?: throw ServerOpsFailure.invalid("playertime 只接受 0..24000 或 day/noon/night/midnight/reset")
        if (value !in 0L..24000L) throw ServerOpsFailure.invalid("playertime 必须在 0..24000")
        return value
    }

    private fun maxHealth(player: Player): Double = runCatching {
        val attributeClass = Class.forName("org.bukkit.attribute.Attribute")
        val attribute = player.javaClass.getMethod("getAttribute", attributeClass)
            .invoke(player, java.lang.Enum.valueOf(attributeClass as Class<out Enum<*>>, "GENERIC_MAX_HEALTH"))
        attribute?.javaClass?.getMethod("getValue")?.invoke(attribute) as? Double
    }.getOrNull() ?: 20.0

    private fun clearInventory(player: Player) {
        player.inventory.clear()
        runCatching { player.inventory.armorContents = arrayOfNulls(4) }
        player.updateInventory()
    }

    private fun setFly(player: Player, enabled: Boolean) {
        player.allowFlight = enabled
        if (!enabled) player.isFlying = false
    }

    /** Folia 必须走异步传送并等待真实结果；普通 Bukkit 仍用主线程同步语义。 */
    private fun teleport(player: Player, value: String) {
        val target = parseLocation(value)
        if (!Folia.isFolia) {
            player.teleport(target)
            return
        }
        val accepted = teleportAsync(player, target)
        if (!accepted) throw ServerOpsFailure("COMMAND_FAILED", "服务端拒绝传送：${player.name}")
    }

    private fun teleportAsync(player: Player, target: Location): Boolean {
        val method = teleportAsyncMethod
            ?: throw ServerOpsFailure.unsupported("当前服务端不支持异步传送")
        val invoked = runCatching { method.invoke(player, target) }.getOrElse {
            throw ServerOpsFailure("COMMAND_FAILED", "异步传送调用失败：" + (it.cause?.message ?: it.message ?: it.javaClass.simpleName))
        }
        return asyncTeleportResult(invoked)
    }

    private fun asyncTeleportResult(invoked: Any?): Boolean {
        val future = invoked as? CompletableFuture<*>
            ?: throw ServerOpsFailure.unsupported("异步传送签名变化，返回值不是 CompletableFuture")
        return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) as? Boolean
            ?: throw ServerOpsFailure.unsupported("异步传送签名变化，结果不是 Boolean")
    }

    /** 解析 `玩家名` 或 `world:x,y,z`；解析失败统一报一个可读原因。 */
    private fun parseLocation(value: String): Location {
        Bukkit.getPlayerExact(value)?.let { target -> return target.location }
        val parsed = parseCoordinates(value) ?: throw ServerOpsFailure.invalid("teleport 需要 玩家名 或 world:x,y,z")
        return Location(parsed.first, parsed.second[0], parsed.second[1], parsed.second[2])
    }

    private fun parseCoordinates(value: String): Pair<World, List<Double>>? {
        val parts = value.split(':', limit = 2)
        if (parts.size != 2) return null
        val world = Bukkit.getWorld(parts[0]) ?: return null
        val coords = parts[1].split(',').map { it.trim().toDoubleOrNull() ?: return null }
        if (coords.size != 3) return null
        return world to coords
    }

    private fun give(player: Player, value: String) {
        val parts = value.split(' ', limit = 2)
        val material = Material.matchMaterial(parts[0]) ?: throw ServerOpsFailure.invalid("未知物品：${parts[0]}")
        val amount = parts.getOrNull(1)?.toIntOrNull() ?: 1
        if (amount <= 0) throw ServerOpsFailure.invalid("数量必须大于 0")
        player.inventory.addItem(ItemStack(material, amount))
        player.updateInventory()
    }

    private fun gameMode(value: String): GameMode =
        runCatching { GameMode.valueOf(value.trim().uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的游戏模式：$value")

    private fun boolOf(value: String, name: String): Boolean =
        value.toBooleanStrictOrNull() ?: throw ServerOpsFailure.invalid("$name 需要 true/false")

    private fun intOf(value: String, name: String): Int =
        value.toIntOrNull() ?: throw ServerOpsFailure.invalid("$name 需要整数")

    private fun doubleOf(value: String, name: String): Double =
        value.toDoubleOrNull() ?: throw ServerOpsFailure.invalid("$name 需要数字")

    private fun floatOf(value: String, name: String): Float =
        value.toFloatOrNull() ?: throw ServerOpsFailure.invalid("$name 需要数字")

    private const val TIMEOUT_SECONDS = 3L

    /*
     * teleportAsync 只存在于 Paper/Folia 运行期 API；当前编译 classpath 是跨版本 Bukkit 适配层，
     * 静态调用编译不过。查找一次并缓存，缺失与签名变化分别显式上报。
     */
    private val teleportAsyncMethod: Method? by lazy {
        runCatching {
            Class.forName("org.bukkit.entity.Entity").getMethod("teleportAsync", Location::class.java)
        }.getOrNull()
    }
}
