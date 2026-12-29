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
        val offline = Proxy.newProxyInstance(
            OfflinePlayer::class.java.classLoader,
            arrayOf(OfflinePlayer::class.java),
        ) { _, method, _ ->
            check(method.name == "getName") { method.name }
            "Alex"
        } as OfflinePlayer
        val result = ServerOpsStatusReader.whitelist(true, server { setOf(offline) })

        assertEquals(WhitelistResult(true, listOf("Alex"), true), result)
    }

    @Test
    fun `名单读取异常不能降级为空名单`() {
        val empty = ServerOpsStatusReader.whitelist(false, server { emptySet() })
        assertEquals(WhitelistResult(true, emptyList(), false), empty)
        assertThrows(IllegalStateException::class.java) {
            ServerOpsStatusReader.whitelist(true, server { error("名单不可用") })
        }
    }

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
