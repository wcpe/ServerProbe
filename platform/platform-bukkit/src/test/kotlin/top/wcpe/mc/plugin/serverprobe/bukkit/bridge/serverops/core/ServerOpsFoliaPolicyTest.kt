package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import taboolib.module.configuration.Configuration
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionRequest
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.BukkitBridgeCommandHandler
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ServerOpsBusinessProvider
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommand
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandRegistry
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.json.Json
import top.wcpe.mc.plugin.serverprobe.core.json.JsonCodec
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject
import java.lang.reflect.Proxy

/** [ServerOpsFoliaPolicy] 的 Folia 动作放行口径。 */
class ServerOpsFoliaPolicyTest {

    private val original = ServerOpsFoliaPolicy.isFolia

    @AfterEach
    fun tearDown() {
        ServerOpsFoliaPolicy.isFolia = original
    }

    @Test
    fun `白名单查询兼容晚到身份且如实标记治理写入限制`() {
        val provider = ServerOpsBusinessProvider()
        val handler = BukkitBridgeCommandHandler()
        ServerOpsFoliaPolicy.isFolia = { false }
        assertTrue(provider.whitelistReadOnly)
        var ready = false
        provider.commandRegistry = BridgeCommandRegistry().apply {
            register(BukkitBridgeCommandHandler.forBridge(handler) { ready })
        }
        ready = true
        assertTrue(provider.whitelistReadOnly)
        provider.commandRegistry = BridgeCommandRegistry().apply {
            register(BukkitBridgeCommandHandler.forBridge(handler) { ready })
        }
        assertFalse(provider.whitelistReadOnly)
        ServerOpsFoliaPolicy.isFolia = { true }
        assertTrue(provider.whitelistReadOnly)
    }

    @Test
    fun `Folia 即使启动时桥已启用也拒绝旧治理入口增删白名单`() {
        ServerOpsFoliaPolicy.isFolia = { true }
        val handler = BukkitBridgeCommandHandler()
        val provider = ServerOpsBusinessProvider()
        var ready = false
        val snapshotOnly = BukkitBridgeCommandHandler.forBridge(handler) { ready }
        ready = true
        val full = BukkitBridgeCommandHandler.forBridge(handler) { ready }
        for (route in listOf(snapshotOnly, full)) {
            provider.commandRegistry = BridgeCommandRegistry().apply { register(route) }
            assertTrue(provider.whitelistReadOnly)
            for (action in listOf("whitelist_add", "whitelist_remove")) {
                val command = BridgeCommand(action, "Alex", "", "request")
                // 完整入口直接验证调度后的指令分派，单测不启动 Bukkit 调度器。
                val result = if (route === handler) handler.dispatch(command) else route.handle(command)
                assertFalse(result.success)
                if (route === handler) assertEquals("UNSUPPORTED: Folia 白名单只读", result.error)
            }
        }
    }

    @Test
    @DisplayName("非 Folia 平台不拦截任何动作")
    fun nonFoliaNeverBlocks() {
        ServerOpsFoliaPolicy.isFolia = { false }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_ENTITY_DETAIL) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_WORLD_UPDATE) }
    }

    @Test
    @DisplayName("Folia 上放行文件类与全局状态动作")
    fun foliaAllowsGlobalAndFileActions() {
        ServerOpsFoliaPolicy.isFolia = { true }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_CONFIG_READ) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_OPERATION_STATUS) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_BANS) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_WHITELIST) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_CONFIG_SET) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_BROADCAST) }
        assertDoesNotThrow { ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_COMMAND_EXECUTE) }
    }

    @Test
    @DisplayName("Folia 上拒绝访问 region 私有状态的读写动作")
    fun foliaBlocksRegionStateActions() {
        ServerOpsFoliaPolicy.isFolia = { true }
        val readFailure = assertThrows(ServerOpsFailure::class.java) {
            ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_ENTITY_DETAIL)
        }
        val writeFailure = assertThrows(ServerOpsFailure::class.java) {
            ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_WORLD_UPDATE)
        }
        assertTrue(readFailure.message.orEmpty().contains("Folia"), readFailure.message.orEmpty())
        assertTrue(writeFailure.message.orEmpty().contains("region"), writeFailure.message.orEmpty())
        assertThrows(ServerOpsFailure::class.java) {
            ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_PLAYER_ADMIN)
        }
        assertThrows(ServerOpsFailure::class.java) {
            ServerOpsFoliaPolicy.checkWrite(ServerOpsBusinessProvider.ACTION_WHITELIST_UPDATE)
        }
        assertThrows(ServerOpsFailure::class.java) {
            ServerOpsFoliaPolicy.checkRead(ServerOpsBusinessProvider.ACTION_STATUS)
        }
    }

    @Test
    @DisplayName("写开关默认关闭时，清单内的配置写动作仍返回 UNSUPPORTED")
    fun disabledWriteReturnsUnsupported() {
        ServerOpsFoliaPolicy.isFolia = { true }
        // 保存未初始化状态，防止全局配置泄漏到其他测试。
        val field = ProbeConfig::class.java.getDeclaredField("conf").apply { isAccessible = true }
        val originalConfig = field.get(null)
        val originalCodec = Json.codec
        try {
            // 单测没有服务端的配置解析器。写开关应在访问任何参数或文件前拒绝调用。
            Json.codec = object : JsonCodec by originalCodec {
                override fun parse(json: String): JsonObject = Proxy.newProxyInstance(
                    JsonObject::class.java.classLoader,
                    arrayOf(JsonObject::class.java),
                ) { _, method, _ -> error("写入关闭时不应读取参数 ${method.name}") } as JsonObject
            }
            ProbeConfig.conf = Proxy.newProxyInstance(
                Configuration::class.java.classLoader,
                arrayOf(Configuration::class.java),
            ) { _, method, args ->
                check(method.name == "getBoolean" && args[0] == "serverops.write-enabled") { method.name }
                args[1]
            } as Configuration
            val provider = ServerOpsBusinessProvider()
            val action = ServerOpsBusinessProvider.ACTION_CONFIG_SET
            assertTrue(provider.manifest().actions.any { it.name == action })
            val result = provider.dispatch(ActionRequest("serverops", action, "{}", "test", null))
            assertFalse(result.success)
            assertEquals("UNSUPPORTED", result.errorCode, result.errorMessage)
        } finally {
            Json.codec = originalCodec
            field.set(null, originalConfig)
        }
    }

    @Test
    @DisplayName("Folia 清单不公布被拦截的读写动作，普通 Bukkit 保留原有动作")
    fun foliaManifestReachabilityMatchesDispatchPolicy() {
        val provider = ServerOpsBusinessProvider()
        ServerOpsFoliaPolicy.isFolia = { false }
        val bukkit = provider.manifest().actions.map { it.name }.toSet()
        ServerOpsFoliaPolicy.isFolia = { true }
        val folia = provider.manifest().actions.map { it.name }.toSet()

        for (action in listOf(
            ServerOpsBusinessProvider.ACTION_STATUS,
            ServerOpsBusinessProvider.ACTION_PLAYERS,
            ServerOpsBusinessProvider.ACTION_WHITELIST_UPDATE,
            ServerOpsBusinessProvider.ACTION_WORLD_UPDATE,
            ServerOpsBusinessProvider.ACTION_PLAYER_ADMIN,
        )) {
            assertTrue(action in bukkit, action)
            assertFalse(action in folia, action)
        }
        assertTrue(ServerOpsBusinessProvider.ACTION_WHITELIST in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_WHITELIST in bukkit)
        assertTrue(ServerOpsBusinessProvider.ACTION_CONFIG_CATALOG in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_PLUGIN_HEALTH in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_CONFIG_SET in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_COMMAND_EXECUTE in folia)
    }
}
