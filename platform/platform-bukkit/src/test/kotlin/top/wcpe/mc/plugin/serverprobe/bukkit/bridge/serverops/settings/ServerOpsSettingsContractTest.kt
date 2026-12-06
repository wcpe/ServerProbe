package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ContractKeys.assertKeys

/**
 * `serverops` 运行设置域回执的键名契约（详见 config 包契约测试的注释）。
 */
class ServerOpsSettingsContractTest {

    @Test
    @DisplayName("设置项条目键集合（七键）")
    fun settingEntryKeys() = assertKeys(
        ServerOpsSettingEntry::class,
        "key", "label", "value", "type", "editable", "hint", "options",
    )

    @Test
    @DisplayName("settings.runtime 报告键集合")
    fun reportKeys() {
        assertKeys(ServerOpsRuntimeSettings.RuntimeSettingsReport::class, "server", "worlds", "collectedAt")
        assertKeys(ServerOpsRuntimeSettings.WorldSettingsGroup::class, "world", "settings")
    }

    @Test
    @DisplayName("setting.set 普通回执键集合")
    fun setReceiptKeys() =
        assertKeys(SetReceipt::class, "key", "value", "requested", "applied", "note")

    @Test
    @DisplayName("setting.set 游戏规则回执键集合")
    fun gameruleReceiptKeys() = assertKeys(GameruleReceipt::class, "key", "value", "applied")

    @Test
    @DisplayName("world.viewdistance 回执键集合")
    fun viewDistanceKeys() =
        assertKeys(ServerOpsWorldSettings.ViewDistanceReceipt::class, "world", "requested", "viewDistance", "applied", "note")
}
