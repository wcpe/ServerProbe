package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ContractKeys.assertKeys

/**
 * `serverops` 写入域回执的键名契约（详见 config 包契约测试的注释）。
 */
class ServerOpsWriteContractTest {

    @Test
    @DisplayName("命令列表快照键集合")
    fun commandListKeys() {
        assertKeys(ServerOpsCommandCenter.CommandListSnapshot::class, "total", "commands")
        assertKeys(
            ServerOpsCommandCenter.CommandDescription::class,
            "name", "description", "usage", "aliases", "permission", "plugin", "namespace",
        )
    }

    @Test
    @DisplayName("帮助快照键集合")
    fun helpKeys() {
        assertKeys(ServerOpsCommandCenter.HelpSnapshot::class, "total", "topics")
        assertKeys(ServerOpsCommandCenter.HelpTopic::class, "name", "short", "full")
    }

    @Test
    @DisplayName("控制台执行回执键集合")
    fun executeKeys() = assertKeys(ServerOpsCommandCenter.ExecuteReceipt::class, "command", "accepted", "note")

    @Test
    @DisplayName("gamerule.set 回执键集合")
    fun gameruleKeys() = assertKeys(ServerOpsControl.GameruleSetReceipt::class, "rule", "value", "worlds")

    @Test
    @DisplayName("world.update 回执键集合")
    fun worldUpdateKeys() =
        assertKeys(ServerOpsControl.WorldUpdateReceipt::class, "world", "applied", "difficulty", "pvp", "time")

    @Test
    @DisplayName("whitelist.update 回执键集合")
    fun whitelistKeys() = assertKeys(ServerOpsControl.WhitelistReceipt::class, "action", "enabled", "players", "kicked")

    @Test
    @DisplayName("player.action 回执键集合")
    fun playerActionKeys() = assertKeys(ServerOpsControl.PlayerActionReceipt::class, "player", "action", "ok", "changed", "note")

    @Test
    @DisplayName("标题/动作栏回执键集合")
    fun messagingKeys() {
        assertKeys(ServerOpsMessaging.TitleReceipt::class, "title", "subtitle", "recipients")
        assertKeys(ServerOpsMessaging.ActionBarReceipt::class, "message", "recipients")
    }

    @Test
    @DisplayName("player.admin 回执键集合")
    fun playerAdminKeys() = assertKeys(ServerOpsPlayerAdmin.AdminReceipt::class, "player", "action", "value", "ok")

    @Test
    @DisplayName("服务级管理回执键集合")
    fun serverAdminKeys() {
        assertKeys(ServerOpsServerAdmin.BroadcastReceipt::class, "message", "online")
        assertKeys(ServerOpsServerAdmin.SaveAllReceipt::class, "saved", "worlds")
        assertKeys(ServerOpsServerAdmin.BanListSnapshot::class, "players", "ips")
        assertKeys(ServerOpsServerAdmin.OperatorListSnapshot::class, "operators")
        assertKeys(ServerOpsServerAdmin.PluginToggleReceipt::class, "plugin", "enabled", "changed")
    }

    @Test
    @DisplayName("世界管理回执键集合")
    fun worldAdminKeys() {
        assertKeys(ServerOpsWorldAdmin.WorldEntry::class, "world", "environment", "type", "seed")
        assertKeys(ServerOpsWorldAdmin.UnloadReceipt::class, "world", "unloaded", "saved")
        assertKeys(ServerOpsWorldAdmin.SaveWorldReceipt::class, "saved")
        assertKeys(ServerOpsWorldAdmin.SaveAllWorldsReceipt::class, "saved", "worlds")
        assertKeys(ServerOpsWorldAdmin.SpawnReceipt::class, "world", "spawn", "note")
        assertKeys(ServerOpsWorldAdmin.SpawnBlock::class, "x", "y", "z")
        assertKeys(
            ServerOpsWorldAdmin.BorderReceipt::class,
            "world", "size", "centerX", "centerZ", "damageAmount", "warningDistance",
        )
    }
}
