package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ServerOpsBusinessProvider

/** [ServerOpsFoliaPolicy] 的 Folia 动作放行口径。 */
class ServerOpsFoliaPolicyTest {

    private val original = ServerOpsFoliaPolicy.isFolia

    @AfterEach
    fun tearDown() {
        ServerOpsFoliaPolicy.isFolia = original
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
            ServerOpsBusinessProvider.ACTION_WHITELIST,
            ServerOpsBusinessProvider.ACTION_WORLD_UPDATE,
            ServerOpsBusinessProvider.ACTION_PLAYER_ADMIN,
        )) {
            assertTrue(action in bukkit, action)
            assertFalse(action in folia, action)
        }
        assertTrue(ServerOpsBusinessProvider.ACTION_CONFIG_CATALOG in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_PLUGIN_HEALTH in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_CONFIG_SET in folia)
        assertTrue(ServerOpsBusinessProvider.ACTION_COMMAND_EXECUTE in folia)
    }
}
