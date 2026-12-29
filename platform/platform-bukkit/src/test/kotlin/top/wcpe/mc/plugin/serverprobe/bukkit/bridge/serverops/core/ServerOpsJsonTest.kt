package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ClassloaderEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginDetailResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginPermissionEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.RuntimeServerSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WhitelistResult

/** serverops 生产编码边界的字面键回归。 */
class ServerOpsJsonTest {

    @Test
    fun `面板可区分空名单和只读状态`() {
        val empty = ServerOpsJson.encode(WhitelistResult(true, emptyList(), true, 0))
        assertTrue(empty.contains("\"enabled\":true"), empty)
        assertTrue(empty.contains("\"players\":[]"), empty)
        assertTrue(empty.contains("\"readOnly\":true"), empty)
        assertTrue(empty.contains("\"unresolvedCount\":0"), empty)
        val editable = ServerOpsJson.encode(WhitelistResult(false, listOf("Alex"), false, 2))
        assertTrue(editable.contains("\"players\":[\"Alex\"]"), editable)
        assertTrue(editable.contains("\"readOnly\":false"), editable)
        assertTrue(editable.contains("\"unresolvedCount\":2"), editable)
    }

    @Test
    @DisplayName("带点号子权限与前缀权限在编码后都保留为字面键")
    fun keepsDottedPermissionKeysLiteral() {
        val result = PluginDetailResult(
            name = "EssentialsX",
            version = "test",
            enabled = true,
            main = "com.example.Essentials",
            apiVersion = null,
            authors = "",
            depends = emptyList(),
            softDepends = emptyList(),
            loadBefore = emptyList(),
            missingDepends = emptyList(),
            missingSoftDepends = emptyList(),
            listeners = 0,
            permissions = listOf(
                PluginPermissionEntry(
                    name = "essentials.gamemode",
                    default = null,
                    children = linkedMapOf(
                        "essentials.gamemode" to true,
                        "essentials.gamemode.others" to true,
                    ),
                ),
            ),
            commands = null,
        )

        val encoded = ServerOpsJson.encode(result)

        assertTrue(encoded.contains("\"children\":{\"essentials.gamemode\":true,\"essentials.gamemode.others\":true}"), encoded)
    }

    @Test
    @DisplayName("运行态服务器分区编码后同时保留白名单开关与能力字段")
    fun keepsWhitelistSwitchAndCapabilityTogether() {
        val result = RuntimeServerSection(
            name = "Paper",
            version = "test",
            bukkitVersion = "test",
            motd = "",
            port = 25565,
            ip = "",
            onlinePlayers = 0,
            maxPlayers = 20,
            onlineMode = false,
            whitelist = false,
            defaultGamemode = "SURVIVAL",
            viewDistance = 10,
            simulationDistance = 10,
            idleTimeout = 0,
            allowNether = true,
            allowEnd = true,
            connectionThrottle = -1,
            spawnRadius = 10,
            uptimeMs = 1L,
            hasWhitelistPermission = true,
        )

        val encoded = ServerOpsJson.encode(result)

        assertTrue(encoded.contains("\"whitelist\":false"), encoded)
        assertTrue(encoded.contains("\"hasWhitelistPermission\":true"), encoded)
    }

    @Test
    @DisplayName("类加载器条目编码后同时保留类型名与标识")
    fun keepsClassloaderTypeAndIdentityTogether() {
        val encoded = ServerOpsJson.encode(ClassloaderEntry(`class` = "PluginClassLoader", identity = 42))

        assertTrue(encoded.contains("\"class\":\"PluginClassLoader\""), encoded)
        assertTrue(encoded.contains("\"identity\":42"), encoded)
    }
}
