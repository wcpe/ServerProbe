package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.forensics.PacketCapturePolicy
import top.wcpe.mc.plugin.serverprobe.core.forensics.PacketTrafficAggregator

class BukkitNettyChannelRegistryTest {
    private val identity = BukkitPacketIdentity(null, null, null)
    private val registry = BukkitNettyChannelRegistry(
        BukkitPacketForensicsRecorder({ true }, PacketTrafficAggregator(), PacketCapturePolicy(emptySet(), emptySet(), 64)),
    )

    private fun connection() = EmbeddedChannel().apply {
        for (name in listOf("decoder", "encoder", "packet_handler")) {
            pipeline().addLast(name, ChannelInboundHandlerAdapter())
        }
    }

    private fun EmbeddedChannel.handlerCount() = pipeline().names().count { it.startsWith("serverprobe-forensics-") }

    @Test
    fun `挂载与拆除均在事件循环中执行且重复通知不会叠加`() {
        val channel = connection()
        try {
            repeat(2) { assertTrue(registry.attach(channel, identity)) }
            assertEquals(0, channel.handlerCount())
            channel.runPendingTasks()
            assertEquals(3, channel.handlerCount())
            registry.detach(channel)
            assertEquals(3, channel.handlerCount())
            channel.runPendingTasks()
            assertEquals(0, channel.handlerCount())
        } finally {
            channel.finishAndReleaseAll()
        }
    }

    @Test
    fun `退出重连和卸载时撤回未执行任务且不干扰新连接`() {
        val first = connection()
        val next = connection()
        try {
            assertTrue(registry.attach(first, identity))
            registry.detach(first)
            first.runPendingTasks()
            assertEquals(0, first.handlerCount())
            assertTrue(registry.attach(first, identity))
            first.runPendingTasks()
            assertTrue(registry.attach(next, identity))
            registry.detachAll()
            first.runPendingTasks()
            next.runPendingTasks()
            assertEquals(0, first.handlerCount())
            assertEquals(0, next.handlerCount())
            assertFalse(registry.attach(next, identity))
        } finally {
            first.finishAndReleaseAll()
            next.finishAndReleaseAll()
        }
    }

    @Test
    fun `关闭中的连接不会遗留待安装任务`() {
        val channel = connection()
        try {
            assertTrue(registry.attach(channel, identity))
            channel.close()
            channel.runPendingTasks()
            assertFalse(registry.attach(channel, identity))
            assertEquals(0, channel.handlerCount())
        } finally {
            channel.finishAndReleaseAll()
        }
    }
}
