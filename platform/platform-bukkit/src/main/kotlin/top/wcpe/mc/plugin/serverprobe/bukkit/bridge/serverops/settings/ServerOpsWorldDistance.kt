package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.bukkit.Bukkit
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 世界级视距/模拟距离的读写（从 [ServerOpsWorldSettings] 按子职责拆出，issue #74）。
 *
 * 两者都是 Paper 扩展 API（跨版本编译 classpath 上没有，走 [ServerOpsReflect] 受控反射），
 * 且共享同一套 2..32 校验与「下发后回读」语义——独立成子域而不是散在通用设置里。
 */
internal object ServerOpsWorldDistance {

    /** `world.viewdistance` 专用动作的回执：带回读校验的实际视距。 */
    data class ViewDistanceReceipt(
        val world: String,
        val requested: Int,
        val viewDistance: Int,
        val applied: Boolean,
        val note: String,
    )

    /** 世界视距：反射调 Paper 扩展的 setViewDistance，不支持就报可读原因。 */
    fun setViewDistance(world: World, raw: String) {
        applyViewDistance(world, requireDistance(raw, "视距"))
    }

    /**
     * `world.viewdistance` 动作入口：按世界名直接设置视距（2..32，Paper 扩展）。
     *
     * 与 `setting.set` 的 `world.<名>.viewDistance` 路径的区别：那条路径走键值对通用分发，
     * 这条是面板「一键调视距」的专用动作。回执带**回读校验**——实测 Paper 1.20.1 上
     * 调了 setter 后 getViewDistance() 仍可能返回启动配置里的值（世界级覆盖与 server 级
     * 默认在有玩家时不同步），不回读会让面板看不出「到底改成了没」。
     */
    fun setViewDistanceAction(worldName: String, distance: Int): ViewDistanceReceipt {
        if (distance < 2 || distance > 32) throw ServerOpsFailure.invalid("视距必须在 2..32 之间")
        val world = Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.noKey("世界 $worldName 不存在")
        return ServerOpsMainThread.call("修改世界视距") {
            applyViewDistance(world, distance)
            val actual = ServerOpsReflect.callOn(world, "getViewDistance") as? Int
            val effective = actual == distance
            ViewDistanceReceipt(
                world = world.name,
                requested = distance,
                viewDistance = actual ?: distance,
                applied = effective,
                note = if (effective) {
                    "已生效；新建/重连的玩家按新视距下发"
                } else {
                    "已下发但回读仍是 $actual：该内核对已加载世界不热改视距，请改 paper.yml 的 view-distance 后重启实例"
                },
            )
        }
    }

    /** 世界模拟距离：同上，Paper 扩展。 */
    fun setSimulationDistance(world: World, raw: String) {
        val value = requireDistance(raw, "模拟距离")
        if (!ServerOpsReflect.supportsOn(world, "setSimulationDistance", 1)) {
            throw ServerOpsFailure.unsupported("当前服务端不支持 World#setSimulationDistance（非 Paper 内核）")
        }
        ServerOpsReflect.callOn(world, "setSimulationDistance", value)
    }

    /** 距离类公共校验：整数 + 2..32 范围；视距与模拟距离共用，throw 收口在这一个函数里。 */
    private fun requireDistance(raw: String, label: String): Int {
        val value = raw.toIntOrNull() ?: throw ServerOpsFailure.invalid("$label 需要整数")
        if (value < 2 || value > 32) throw ServerOpsFailure.invalid("$label 必须在 2..32 之间")
        return value
    }

    /** 反射下发视距；不支持时抛可读原因。 */
    private fun applyViewDistance(world: World, value: Int) {
        if (!ServerOpsReflect.supportsOn(world, "setViewDistance", 1)) {
            throw ServerOpsFailure.unsupported("当前服务端不支持 World#setViewDistance（非 Paper 内核）")
        }
        ServerOpsReflect.callOn(world, "setViewDistance", value)
    }
}
