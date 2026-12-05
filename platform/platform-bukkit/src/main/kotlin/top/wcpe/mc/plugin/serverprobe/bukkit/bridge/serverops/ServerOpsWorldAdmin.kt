package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType

/** 世界级管理：创建/卸载/保存/出生点/世界边界。 */
internal object ServerOpsWorldAdmin {

    /** 出生点参数（打包避免长参数表）。 */
    data class SpawnPoint(
        val world: String,
        val x: Double,
        val y: Double,
        val z: Double,
        val yaw: Float,
        val pitch: Float,
    )

    /** 世界边界参数。 */
    data class BorderUpdate(
        val world: String,
        val size: Double?,
        val centerX: Double?,
        val centerZ: Double?,
        val damageAmount: Double?,
        val warningDistance: Int?,
    )

    /** 创建一个新世界。 */
    fun create(name: String, environment: String, type: String, seed: String): Map<String, Any?> {
        requireWorldName(name)
        if (Bukkit.getWorld(name) != null) throw ServerOpsFailure("WORLD_EXISTS", "世界已存在：$name")
        val creator = WorldCreator(name)
        creator.environment(environmentOf(environment))
        if (type.isNotBlank()) creator.type(worldTypeOf(type))
        if (seed.isNotBlank()) creator.seed(seed.toLongOrNull() ?: seed.hashCode().toLong())
        val world = Bukkit.createWorld(creator)
            ?: throw ServerOpsFailure("WORLD_CREATE_FAILED", "创建世界失败：$name")
        return worldEntry(world)
    }

    /** 卸载世界（可先保存）。 */
    fun unload(name: String, save: Boolean): Map<String, Any?> {
        val world = Bukkit.getWorld(name)
        val blocker = unloadBlocker(world)
        if (blocker != null) throw ServerOpsFailure("WORLD_IN_USE", blocker)
        val target = world!!
        if (save) target.save()
        if (!Bukkit.unloadWorld(target, save)) throw ServerOpsFailure("WORLD_UNLOAD_FAILED", "卸载失败：$name")
        return linkedMapOf("world" to name, "unloaded" to true, "saved" to save)
    }

    /** 卸载前的阻塞原因；null 表示可以卸。 */
    private fun unloadBlocker(world: World?): String? {
        if (world == null) return "世界不存在"
        val defaultWorld = Bukkit.getWorlds().firstOrNull()
        if (defaultWorld != null && defaultWorld.name == world.name) return "默认世界不能卸载：${world.name}"
        if (world.players.isNotEmpty()) return "世界里还有玩家，不能卸载：${world.name}"
        return null
    }

    /** 保存一个世界（不传名字则保存全部）。 */
    fun save(name: String): Map<String, Any?> {
        if (name.isBlank()) {
            Bukkit.savePlayers()
            Bukkit.getWorlds().forEach { world -> runCatching { world.save() } }
            return linkedMapOf("saved" to "all", "worlds" to Bukkit.getWorlds().map { it.name })
        }
        val world = Bukkit.getWorld(name) ?: throw ServerOpsFailure.invalid("世界不存在：$name")
        world.save()
        return linkedMapOf("saved" to name)
    }

    /** 设置出生点。 */
    fun setSpawn(point: SpawnPoint): Map<String, Any?> {
        val world = Bukkit.getWorld(point.world) ?: throw ServerOpsFailure.invalid("世界不存在：${point.world}")
        val x = kotlin.math.floor(point.x).toInt()
        val y = kotlin.math.floor(point.y).toInt()
        val z = kotlin.math.floor(point.z).toInt()
        if (!world.setSpawnLocation(x, y, z)) {
            throw ServerOpsFailure("COMMAND_FAILED", "服务端拒绝更新出生点：${point.world}")
        }
        val actual = world.spawnLocation
        return linkedMapOf(
            "world" to point.world,
            "spawn" to linkedMapOf("x" to actual.blockX, "y" to actual.blockY, "z" to actual.blockZ),
            "note" to "当前接口按方块坐标保存；yaw/pitch 未随出生点写入",
        )
    }

    /** 调整世界边界。 */
    fun setBorder(update: BorderUpdate): Map<String, Any?> {
        val world = Bukkit.getWorld(update.world) ?: throw ServerOpsFailure.invalid("世界不存在：${update.world}")
        val border = world.worldBorder
        if (update.size != null && update.size > 0) border.size = update.size
        if (update.centerX != null && update.centerZ != null) {
            border.center = org.bukkit.Location(world, update.centerX, 0.0, update.centerZ)
        }
        if (update.damageAmount != null) border.damageAmount = update.damageAmount
        if (update.warningDistance != null) border.warningDistance = update.warningDistance
        return linkedMapOf(
            "world" to update.world,
            "size" to border.size,
            "centerX" to border.center.x,
            "centerZ" to border.center.z,
            "damageAmount" to border.damageAmount,
            "warningDistance" to border.warningDistance,
        )
    }

    private fun requireWorldName(name: String) {
        if (name.isBlank() || name.contains('/') || name.contains('\\')) {
            throw ServerOpsFailure.invalid("世界名不合法：$name")
        }
    }

    private fun environmentOf(value: String): World.Environment =
        runCatching { World.Environment.valueOf(value.uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的环境：$value")

    private fun worldTypeOf(value: String): WorldType =
        runCatching { WorldType.valueOf(value.uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的世界类型：$value")

    @Suppress("DEPRECATION")
    private fun worldEntry(world: World): Map<String, Any?> = linkedMapOf(
        "world" to world.name,
        "environment" to world.environment.name,
        "type" to runCatching { world.worldType?.name ?: "" }.getOrDefault(""),
        "seed" to runCatching { world.seed }.getOrDefault(0L),
    )
}
