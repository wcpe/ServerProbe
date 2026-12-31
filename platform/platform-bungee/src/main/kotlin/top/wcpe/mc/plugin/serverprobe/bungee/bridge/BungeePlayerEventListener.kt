package top.wcpe.mc.plugin.serverprobe.bungee.bridge

import net.md_5.bungee.api.event.PlayerDisconnectEvent
import net.md_5.bungee.api.event.PostLoginEvent
import net.md_5.bungee.api.event.ServerSwitchEvent
import net.md_5.bungee.api.plugin.Listener
import net.md_5.bungee.event.EventHandler
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.platform.util.bungeePlugin
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeClient
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service

/** 独立模式无接收方，不注册玩家路由事件。网络流量监听独立运行。 */
@Service
@PlatformSide(Platform.BUNGEE)
class BungeePlayerEventListener {

    @Inject
    lateinit var bridgeClient: BridgeClient

    private var subscription: AutoCloseable? = null

    @PostEnable
    fun start() {
        if (Platform.CURRENT != Platform.BUNGEE || subscription != null) return
        val plugin = bungeePlugin
        val manager = plugin.proxy.pluginManager
        val listener = BungeePlayerRoutes(bridgeClient)
        subscription = bridgeClient.observePlayerEvents { active ->
            if (active) manager.registerListener(plugin, listener) else manager.unregisterListener(listener)
        }
    }

    @PreDestroy
    fun stop() {
        subscription?.close()
        subscription = null
    }
}

/** 由 BungeeCord 注册原生回调，保留原来的优先级和三种事件的字段。 */
@PlatformSide(Platform.BUNGEE)
class BungeePlayerRoutes(private val bridgeClient: BridgeClient) : Listener {

    /**
     * 玩家连入代理:上报 player_join(代理视角入网,尚未落到具体子服)。
     *
     * @param event 代理登录完成事件。
     */
    @EventHandler(priority = -1)
    fun onPostLogin(event: PostLoginEvent) {
        val player = event.player
        bridgeClient.emitPlayerEvent(
            EVENT_PLAYER_JOIN,
            mapOf(
                FIELD_PLAYER_NAME to player.name,
                FIELD_PLAYER_UUID to player.uniqueId.toString(),
            )
        )
    }

    /**
     * 玩家进入/切换子服:上报 cross_server(from→to)。
     *
     * [ServerSwitchEvent.getFrom] 在玩家首次进入子服时为 null(尚无来源子服),此时 fromServer 留空、
     * 由下游按「进入子服」处理;切换时 from 为原子服、to 为当前子服([net.md_5.bungee.api.connection.ProxiedPlayer.getServer]).
     *
     * @param event 子服切换事件。
     */
    @EventHandler(priority = -1)
    fun onServerSwitch(event: ServerSwitchEvent) {
        val player = event.player
        val to = player.server?.info?.name.orEmpty()
        val from = event.from?.name.orEmpty()
        bridgeClient.emitPlayerEvent(
            EVENT_CROSS_SERVER,
            mapOf(
                FIELD_PLAYER_NAME to player.name,
                FIELD_PLAYER_UUID to player.uniqueId.toString(),
                FIELD_FROM_SERVER to from,
                FIELD_TO_SERVER to to,
            )
        )
    }

    /**
     * 玩家离开代理:上报 player_quit(代理视角离网)。
     *
     * @param event 代理断开事件。
     */
    @EventHandler(priority = -1)
    fun onDisconnect(event: PlayerDisconnectEvent) {
        val player = event.player
        bridgeClient.emitPlayerEvent(
            EVENT_PLAYER_QUIT,
            mapOf(
                FIELD_PLAYER_NAME to player.name,
                FIELD_PLAYER_UUID to player.uniqueId.toString(),
            )
        )
    }

    private companion object {
        /** 事件子类型:玩家进入(代理视角入网)。 */
        const val EVENT_PLAYER_JOIN = "player_join"

        /** 事件子类型:玩家离开(代理视角离网)。 */
        const val EVENT_PLAYER_QUIT = "player_quit"

        /** 事件子类型:跨服路由。 */
        const val EVENT_CROSS_SERVER = "cross_server"

        /** 结构化字段:玩家名(键名须与 Worker 解析约定一致)。 */
        const val FIELD_PLAYER_NAME = "playerName"

        /** 结构化字段:玩家 UUID。 */
        const val FIELD_PLAYER_UUID = "playerUuid"

        /** 结构化字段:来源子服。 */
        const val FIELD_FROM_SERVER = "fromServer"

        /** 结构化字段:目标子服。 */
        const val FIELD_TO_SERVER = "toServer"
    }
}
