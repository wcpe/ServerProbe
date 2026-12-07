package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import taboolib.platform.Folia
import java.lang.reflect.Method
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/**
 * 玩家传送的实现细节（从 [ServerOpsPlayerAdmin] 按子职责拆出，issue #74）。
 *
 * Folia 必须走异步传送并等待真实结果；普通 Bukkit 仍用主线程同步语义。
 * `teleportAsync` 只存在于 Paper/Folia 运行期 API；当前编译 classpath 是跨版本
 * Bukkit 适配层，静态调用编译不过——查找一次并缓存，缺失与签名变化分别显式上报。
 */
internal object ServerOpsPlayerTeleport {

    /** 执行 teleport 动作：`玩家名` 或 `world:x,y,z` 两种目标写法。 */
    fun teleport(player: Player, value: String) {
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
