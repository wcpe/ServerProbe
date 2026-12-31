package top.wcpe.mc.plugin.serverprobe.bungee.bridge

import net.md_5.bungee.api.config.ServerInfo
import net.md_5.bungee.api.connection.ProxiedPlayer
import net.md_5.bungee.api.connection.Server
import net.md_5.bungee.api.event.PlayerDisconnectEvent
import net.md_5.bungee.api.event.PostLoginEvent
import net.md_5.bungee.api.event.ServerSwitchEvent
import net.md_5.bungee.event.EventHandler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeClient
import java.lang.reflect.Proxy
import java.util.UUID

class BungeePlayerEventListenerTest {
    @Test
    fun `代理路由事件保留原优先级以及首次落服和跨服语义`() {
        val bridge = BridgeClient()
        val callback = BungeePlayerRoutes(bridge)
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val sink: (String, Map<String, String>) -> Unit = { type, fields -> events.add(type to fields) }
        val route = BridgeClient::class.java.getDeclaredField("playerEvents").apply { isAccessible = true }.get(bridge)
        val publish = route.javaClass.methods.single { it.name == "publish" }
        val source = proxy<ServerInfo>(mapOf("getName" to "lobby"))
        val target = proxy<ServerInfo>(mapOf("getName" to "arena"))
        val connection = proxy<Server>(mapOf("getInfo" to target))
        val id = UUID.nameUUIDFromBytes("fixture".toByteArray())
        val player = proxy<ProxiedPlayer>(mapOf("getName" to "Fixture", "getServer" to connection, "getUniqueId" to id))

        callback.onPostLogin(PostLoginEvent(player))
        assertEquals(0, events.size)
        publish.invoke(route, sink)
        callback.onPostLogin(PostLoginEvent(player))
        callback.onServerSwitch(ServerSwitchEvent(player, null))
        callback.onServerSwitch(ServerSwitchEvent(player, source))
        callback.onDisconnect(PlayerDisconnectEvent(player))
        assertEquals(listOf("player_join", "cross_server", "cross_server", "player_quit"), events.map { it.first })
        assertEquals("", events[1].second["fromServer"])
        assertEquals("lobby", events[2].second["fromServer"])
        assertEquals("arena", events[2].second["toServer"])
        events.forEach { (_, data) ->
            assertEquals("Fixture", data["playerName"])
            assertEquals(id.toString(), data["playerUuid"])
        }
        val methods = callback.javaClass.methods.mapNotNull { it.getAnnotation(EventHandler::class.java) }
        assertEquals(listOf(-1, -1, -1), methods.map { it.priority.toInt() })
    }

    private inline fun <reified T> proxy(values: Map<String, Any>): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> values[method.name] } as T
}
