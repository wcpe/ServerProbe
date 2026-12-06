package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsPayload
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsCommandCenter
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsMessaging
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsPlayerAdmin
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsServerAdmin
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin

/**
 * 管理类动作的分派（命令/广播/保存/玩家管理/世界管理/插件启停）。
 *
 * 从 Provider 里拆出来，是为了让 `ServerOpsBusinessProvider` 的函数数量留在
 * detekt 的对象阈值内；也让「读/写分派」与「具体管理实现」各自可读。
 */
internal object ServerOpsAdminDispatch {

    /** 读类管理动作；未命中返回 null。 */
    fun read(action: String): Any? = when (action) {
        ServerOpsBusinessProvider.ACTION_COMMANDS ->
            ServerOpsMainThread.call("读取命令列表") { ServerOpsCommandCenter.commands() }
        ServerOpsBusinessProvider.ACTION_HELP ->
            ServerOpsMainThread.call("读取帮助主题") { ServerOpsCommandCenter.help() }
        ServerOpsBusinessProvider.ACTION_BANS ->
            ServerOpsMainThread.call("读取封禁名单") { ServerOpsServerAdmin.bans() }
        ServerOpsBusinessProvider.ACTION_OPS ->
            ServerOpsMainThread.call("读取管理员名单") { ServerOpsServerAdmin.operators() }
        else -> null
    }

    /** 写类管理动作；未命中返回 null。 */
    fun write(action: String, payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any? = when (action) {
        ServerOpsBusinessProvider.ACTION_COMMAND_EXECUTE -> executeCommand(payload)
        ServerOpsBusinessProvider.ACTION_BROADCAST -> broadcast(payload)
        ServerOpsBusinessProvider.ACTION_SAVE_ALL ->
            ServerOpsMainThread.call("保存全服") { ServerOpsServerAdmin.saveAll() }
        ServerOpsBusinessProvider.ACTION_PLAYER_ADMIN -> playerAdmin(payload)
        ServerOpsBusinessProvider.ACTION_WORLD_CREATE -> worldCreate(payload)
        ServerOpsBusinessProvider.ACTION_WORLD_UNLOAD -> worldUnload(payload)
        ServerOpsBusinessProvider.ACTION_WORLD_SAVE -> worldSave(payload)
        ServerOpsBusinessProvider.ACTION_WORLD_SPAWN -> worldSpawn(payload)
        ServerOpsBusinessProvider.ACTION_WORLD_BORDER -> worldBorder(payload)
        ServerOpsBusinessProvider.ACTION_PLUGIN_TOGGLE -> pluginToggle(payload)
        ServerOpsBusinessProvider.ACTION_TITLE -> ServerOpsMessaging.title(payload)
        ServerOpsBusinessProvider.ACTION_ACTIONBAR -> ServerOpsMessaging.actionBar(payload)
        else -> null
    }

    private fun executeCommand(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("执行控制台命令") {
            ServerOpsCommandCenter.execute(ServerOpsPayload.requireString(payload, "command"))
        }

    private fun broadcast(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("全服广播") {
            ServerOpsServerAdmin.broadcast(ServerOpsPayload.requireString(payload, "message"))
        }

    private fun playerAdmin(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("玩家管理") {
            ServerOpsPlayerAdmin.admin(
                ServerOpsPayload.requireString(payload, "action"),
                ServerOpsPayload.requireString(payload, "player"),
                ServerOpsPayload.optionalString(payload, "value").orEmpty(),
            )
        }

    private fun worldCreate(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("创建世界") {
            ServerOpsWorldAdmin.create(
                ServerOpsPayload.requireString(payload, "name"),
                ServerOpsPayload.optionalString(payload, "environment") ?: "NORMAL",
                ServerOpsPayload.optionalString(payload, "worldType") ?: "NORMAL",
                ServerOpsPayload.optionalString(payload, "seed").orEmpty(),
            )
        }

    private fun worldUnload(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("卸载世界") {
            ServerOpsWorldAdmin.unload(
                ServerOpsPayload.requireString(payload, "world"),
                ServerOpsPayload.optionalBoolean(payload, "save") ?: true,
            )
        }

    private fun worldSave(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("保存世界") {
            ServerOpsWorldAdmin.save(ServerOpsPayload.optionalString(payload, "world").orEmpty())
        }

    private fun worldSpawn(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("设置出生点") {
            ServerOpsWorldAdmin.setSpawn(
                ServerOpsWorldAdmin.SpawnPoint(
                    world = ServerOpsPayload.requireString(payload, "world"),
                    x = ServerOpsPayload.optionalDouble(payload, "x") ?: throw ServerOpsFailure.invalid("缺少 x"),
                    y = ServerOpsPayload.optionalDouble(payload, "y") ?: throw ServerOpsFailure.invalid("缺少 y"),
                    z = ServerOpsPayload.optionalDouble(payload, "z") ?: throw ServerOpsFailure.invalid("缺少 z"),
                    yaw = (ServerOpsPayload.optionalDouble(payload, "yaw") ?: 0.0).toFloat(),
                    pitch = (ServerOpsPayload.optionalDouble(payload, "pitch") ?: 0.0).toFloat(),
                ),
            )
        }

    private fun worldBorder(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("调整世界边界") {
            ServerOpsWorldAdmin.setBorder(
                ServerOpsWorldAdmin.BorderUpdate(
                    world = ServerOpsPayload.requireString(payload, "world"),
                    size = ServerOpsPayload.optionalDouble(payload, "size"),
                    centerX = ServerOpsPayload.optionalDouble(payload, "centerX"),
                    centerZ = ServerOpsPayload.optionalDouble(payload, "centerZ"),
                    damageAmount = ServerOpsPayload.optionalDouble(payload, "damageAmount"),
                    warningDistance = ServerOpsPayload.optionalInt(payload, "warningDistance", 0, 100_000),
                ),
            )
        }

    private fun pluginToggle(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any =
        ServerOpsMainThread.call("插件启停") {
            ServerOpsServerAdmin.togglePlugin(
                ServerOpsPayload.requireString(payload, "plugin"),
                ServerOpsPayload.optionalBoolean(payload, "enabled") ?: throw ServerOpsFailure.invalid("缺少 enabled"),
            )
        }
}
