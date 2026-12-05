package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.WorldCreator
import org.bukkit.WorldType
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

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

    /** 世界概要回执（创建世界的返回）。 */
    data class WorldEntry(
        val world: String,
        val environment: String,
        val type: String,
        val seed: Long,
    )

    /** 创建一个新世界。 */
    fun create(name: String, environment: String, type: String, seed: String): WorldEntry {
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

    /** 卸载回执。 */
    data class UnloadReceipt(
        val world: String,
        val unloaded: Boolean,
        val saved: Boolean,
    )

    /** 卸载世界（可先保存）。 */
    fun unload(name: String, save: Boolean): UnloadReceipt {
        val world = requireUnloadable(name)
        if (save) world.save()
        if (!Bukkit.unloadWorld(world, save)) throw ServerOpsFailure("WORLD_UNLOAD_FAILED", "卸载失败：$name")
        return UnloadReceipt(world = name, unloaded = true, saved = save)
    }

    private fun requireUnloadable(name: String): World {
        val world = Bukkit.getWorld(name) ?: throw ServerOpsFailure("WORLD_IN_USE", "世界不存在")
        val blocker = unloadBlocker(world)
        if (blocker != null) throw ServerOpsFailure("WORLD_IN_USE", blocker)
        return world
    }

    /** 卸载前的阻塞原因；null 表示可以卸。 */
    private fun unloadBlocker(world: World): String? {
        val defaultWorld = Bukkit.getWorlds().firstOrNull()
        if (defaultWorld != null && defaultWorld.name == world.name) return "默认世界不能卸载：${world.name}"
        if (world.players.isNotEmpty()) return "世界里还有玩家，不能卸载：${world.name}"
        return null
    }

    /**
     * `world.save` 回执（密封类型）。
     *
     * 线上契约两种形状：保存全部时是 `{saved:"all",worlds:[...]}`，
     * 保存单个世界时只有 `{saved:<名字>}`——历史形状，面板按原样消费，字节不可变。
     */
    sealed interface SaveOutcome

    /** 保存全部世界的回执。 */
    data class SaveAllWorldsReceipt(
        val saved: String,
        val worlds: List<String>,
    ) : SaveOutcome

    /** 保存单个世界的回执。 */
    data class SaveWorldReceipt(
        val saved: String,
    ) : SaveOutcome

    /** 保存一个世界（不传名字则保存全部）。 */
    fun save(name: String): SaveOutcome {
        if (name.isBlank()) {
            Bukkit.savePlayers()
            Bukkit.getWorlds().forEach { world -> runCatching { world.save() } }
            return SaveAllWorldsReceipt(saved = "all", worlds = Bukkit.getWorlds().map { it.name })
        }
        val world = Bukkit.getWorld(name) ?: throw ServerOpsFailure.invalid("世界不存在：$name")
        world.save()
        return SaveWorldReceipt(saved = name)
    }

    /** 出生点方块坐标（`world.spawn` 回执的嵌套结构）。 */
    data class SpawnBlock(
        val x: Int,
        val y: Int,
        val z: Int,
    )

    /** 设置出生点回执：回读实际生效的方块坐标。 */
    data class SpawnReceipt(
        val world: String,
        val spawn: SpawnBlock,
        val note: String,
    )

    /** 设置出生点。 */
    fun setSpawn(point: SpawnPoint): SpawnReceipt {
        val world = Bukkit.getWorld(point.world) ?: throw ServerOpsFailure.invalid("世界不存在：${point.world}")
        val x = kotlin.math.floor(point.x).toInt()
        val y = kotlin.math.floor(point.y).toInt()
        val z = kotlin.math.floor(point.z).toInt()
        if (!world.setSpawnLocation(x, y, z)) {
            throw ServerOpsFailure("COMMAND_FAILED", "服务端拒绝更新出生点：${point.world}")
        }
        val actual = world.spawnLocation
        return SpawnReceipt(
            world = point.world,
            spawn = SpawnBlock(x = actual.blockX, y = actual.blockY, z = actual.blockZ),
            note = "当前接口按方块坐标保存；yaw/pitch 未随出生点写入",
        )
    }

    /** 世界边界回执：回读调整后的实况。 */
    data class BorderReceipt(
        val world: String,
        val size: Double,
        val centerX: Double,
        val centerZ: Double,
        val damageAmount: Double,
        val warningDistance: Int,
    )

    /** 调整世界边界。 */
    fun setBorder(update: BorderUpdate): BorderReceipt {
        val world = Bukkit.getWorld(update.world) ?: throw ServerOpsFailure.invalid("世界不存在：${update.world}")
        validateBorder(update)
        val border = world.worldBorder
        if (update.size != null) border.size = update.size
        if (update.centerX != null && update.centerZ != null) {
            border.center = org.bukkit.Location(world, update.centerX, 0.0, update.centerZ)
        }
        if (update.damageAmount != null) border.damageAmount = update.damageAmount
        if (update.warningDistance != null) border.warningDistance = update.warningDistance
        return BorderReceipt(
            world = update.world,
            size = border.size,
            centerX = border.center.x,
            centerZ = border.center.z,
            damageAmount = border.damageAmount,
            warningDistance = border.warningDistance,
        )
    }

    private fun validateBorder(update: BorderUpdate) {
        if (update.size != null && update.size <= 0) throw ServerOpsFailure.invalid("世界边界大小必须为正数")
        if ((update.centerX == null) != (update.centerZ == null)) {
            throw ServerOpsFailure.invalid("世界边界中心需要同时提供 centerX 与 centerZ")
        }
    }

    private fun requireWorldName(name: String) {
        if (invalidWorldName(name)) throw ServerOpsFailure.invalid("世界名不合法：$name")
    }

    private fun invalidWorldName(name: String): Boolean =
        name.isBlank() || name in RESERVED_WORLD_NAMES || ILLEGAL_WORLD_NAME_CHARS.any { name.contains(it) } ||
            name.any { it.isWhitespace() || it.isISOControl() }

    private val RESERVED_WORLD_NAMES = setOf(".", "..")
    // 世界名会落进磁盘目录路径；空白/控制字符除了路径怪异，还会在面板与日志里变成注入字符。
    private val ILLEGAL_WORLD_NAME_CHARS = charArrayOf('/', '\\', ':')

    private fun environmentOf(value: String): World.Environment =
        runCatching { World.Environment.valueOf(value.uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的环境：$value")

    private fun worldTypeOf(value: String): WorldType =
        runCatching { WorldType.valueOf(value.uppercase()) }.getOrNull()
            ?: throw ServerOpsFailure.invalid("非法的世界类型：$value")

    @Suppress("DEPRECATION")
    private fun worldEntry(world: World): WorldEntry = WorldEntry(
        world = world.name,
        environment = world.environment.name,
        type = runCatching { world.worldType?.name ?: "" }.getOrDefault(""),
        seed = runCatching { world.seed }.getOrDefault(0L),
    )
}
