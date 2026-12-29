package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import org.bukkit.OfflinePlayer
import org.bukkit.Server
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

class ServerOpsWhitelistTest {

    @Test
    fun `读取全局档案只取姓名不访问玩家区域状态`() {
        val result = ServerOpsStatusReader.whitelist(true, server { setOf(profile("Alex")) })
        assertEquals(WhitelistResult(true, listOf("Alex"), true, 0), result)
    }

    @Test
    fun `无法解析姓名时保留已知档案并报告缺失数量`() {
        val partial = ServerOpsStatusReader.whitelist(
            true,
            server { setOf(profile("Steve"), profile(null), profile("  "), profile("Alex")) },
        )
        assertEquals(WhitelistResult(true, listOf("Alex", "Steve"), true, 2), partial)
        val unknown = ServerOpsStatusReader.whitelist(false, server { setOf(profile(null)) })
        assertEquals(WhitelistResult(true, emptyList(), false, 1), unknown)
    }

    @Test
    fun `名单读取异常不能降级为空名单`() {
        val empty = ServerOpsStatusReader.whitelist(false, server { emptySet() })
        assertEquals(WhitelistResult(true, emptyList(), false, 0), empty)
        assertThrows(IllegalStateException::class.java) {
            ServerOpsStatusReader.whitelist(true, server { error("名单不可用") })
        }
    }

    private fun profile(name: String?): OfflinePlayer = Proxy.newProxyInstance(
        OfflinePlayer::class.java.classLoader,
        arrayOf(OfflinePlayer::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getName" -> name
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args[0]
            else -> error("意外访问 ${method.name}")
        }
    } as OfflinePlayer

    private fun server(roster: () -> Set<OfflinePlayer>): Server = Proxy.newProxyInstance(
        Server::class.java.classLoader,
        arrayOf(Server::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "hasWhitelist" -> true
            "getWhitelistedPlayers" -> roster()
            else -> error("意外访问 ${method.name}")
        }
    } as Server
}
