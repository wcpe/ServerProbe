package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.channel.Channel
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 锁定 Spigot 连接对象图中超出旧四层预算的 Channel 仍可被定位。 */
class BukkitPlayerChannelLocatorTest {

    @Test
    fun useCurrentConnectionEvenWhenAnotherChannelIsCloserToRoot() {
        val first = EmbeddedChannel()
        val second = EmbeddedChannel()
        val firstPlayer = SpigotPlayer(second, PlayerConnection(NetworkManager(first)))
        val secondPlayer = SpigotPlayer(first, PlayerConnection(NetworkManager(second)))

        assertSame(first, BukkitPlayerChannelLocator.findFromHandle(firstPlayer))
        assertNull(BukkitPlayerChannelLocator.findFromHandle(SpigotPlayer(first, null)))
        assertSame(second, BukkitPlayerChannelLocator.findFromHandle(secondPlayer))
    }

    @Test
    fun findMojangConnectionDeclaredOnCommonListener() {
        val channel = EmbeddedChannel()
        val player = MojangPlayer(EmbeddedChannel(), ServerGamePacketListenerImpl(Connection(channel)))

        assertSame(channel, BukkitPlayerChannelLocator.findFromHandle(player))
    }

    @Test
    fun recoverWhenCachedPathNoLongerMatchesThisInstance() {
        val channel = EmbeddedChannel()
        val other = EmbeddedChannel()
        assertSame(channel, BukkitPlayerChannelLocator.findFromHandle(Root(LevelOne(channel))))
        assertSame(other, BukkitPlayerChannelLocator.findFromHandle(Root(LevelTwo(LevelThree(other)))))
        assertNull(BukkitPlayerChannelLocator.findFromHandle(Root(LevelTwo(LevelThree(Any())))))
        assertSame(channel, BukkitPlayerChannelLocator.findFromHandle(Root(LevelOne(channel))))
    }

    @Test
    fun findChannelBeyondLegacyGraphBudget() {
        val channel = EmbeddedChannel()
        val root = Root(LevelOne(LevelTwo(LevelThree(LevelFour(LevelFive(channel))))))

        assertSame(channel, BukkitPlayerChannelLocator.findFromHandle(root))
    }

    @Test
    fun accessPipelineByStringNameWhenNettyAlsoExposesClassOverloads() {
        val channel = EmbeddedChannel()
        channel.pipeline().addLast("decoder", ChannelInboundHandlerAdapter())
        val pipeline = ChannelPipelineAccess.create(channel)!!

        assertTrue(pipeline.addBefore("decoder", "serverprobe", ChannelInboundHandlerAdapter()))
        assertTrue(pipeline.contains("serverprobe"))

        pipeline.remove(listOf("serverprobe"))

        assertFalse(pipeline.contains("serverprobe"))
        channel.finishAndReleaseAll()
    }

    @Test
    fun resolveChannelFromMojangPayloadIdentifierField() {
        val packet = PacketPlayInCustomPayload(Payload(Identifier()))

        assertEquals("serverprobe:test", PluginMessageChannel.resolve(packet))
    }

    @Test
    fun resolveChannelFromSpigotObfuscatedAccessor() {
        val packet = PacketPlayInCustomPayloadWithAccessor()

        assertEquals("serverprobe:test", PluginMessageChannel.resolve(packet))
    }

    private class SpigotPlayer(val unrelated: Channel, val c: PlayerConnection?)
    private class PlayerConnection(val h: NetworkManager)
    private class NetworkManager(val m: Channel)
    private class MojangPlayer(val unrelated: Channel, val listener: ServerGamePacketListenerImpl)
    private open class CommonListener(val connection: Connection)
    private class ServerGamePacketListenerImpl(connection: Connection) : CommonListener(connection)
    private class Connection(val channel: Channel)

    private class Root(val child: Any)
    private class LevelOne(val child: Any)
    private class LevelTwo(val child: Any)
    private class LevelThree(val child: Any)
    private class LevelFour(val child: Any)
    private class LevelFive(val channel: Channel)
    private class PacketPlayInCustomPayload(val payload: Payload)
    private class PacketPlayInCustomPayloadWithAccessor {
        fun a(): Identifier = Identifier()
    }
    private class Payload(val identifier: Identifier)
    private class Identifier {
        override fun toString(): String = "serverprobe:test"
    }
}
