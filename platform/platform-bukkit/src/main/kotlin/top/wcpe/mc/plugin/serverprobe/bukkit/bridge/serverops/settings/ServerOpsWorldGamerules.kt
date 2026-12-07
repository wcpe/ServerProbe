package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsRules

/**
 * 世界级游戏规则的读写（从 [ServerOpsWorldSettings] 按子职责拆出，issue #74）。
 *
 * 游戏规则清单：规则名来自服务端枚举（运行期可变），但**每一项的键结构固定**
 * （key/label/value/type/editable/hint/options），所以仍用共享设置项承载——
 * 「键是数据」指的是 gamerule 名称出现在 key 的**值**里，不是结构本身的键。
 */
internal object ServerOpsWorldGamerules {

    /** 一个世界的全部游戏规则设置项。 */
    fun gamerules(world: World): List<ServerOpsSettingEntry> = ServerOpsRules.NAMES.mapNotNull { rule ->
        val value = runCatching { world.getGameRuleValue(rule) }.getOrNull()
        if (value.isNullOrBlank()) {
            null
        } else {
            ServerOpsSettingEntry(
                key = "world.${ServerOpsWorldSettings.encodeWorld(world.name)}.gamerule.$rule",
                label = rule,
                value = value,
                type = "string",
                editable = true,
            )
        }
    }

    /** 写入一条游戏规则；回执是三键形状（无 requested/note），与普通设置不同——保持线上契约原样。 */
    @Suppress("DEPRECATION")
    fun setGamerule(parts: List<String>, world: World, rawValue: String): GameruleReceipt {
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
        return GameruleReceipt(key = parts.joinToString("."), value = rawValue, applied = true)
    }
}
