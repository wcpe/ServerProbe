package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.net.InetSocketAddress
import java.util.UUID

/** 代理 Netty 解码包和原始字节的配对测试。 */
class ReflectiveNettyForensicsTest {

    /** 已解码的插件消息应保留平台前缀和频道，供双白名单判定。 */
    @Test
    fun `解码插件消息与原始字节配对`() {
        val observations = ArrayList<PacketForensicsObservation>()
        val recorder = NettyPacketForensicsRecorder(
            enqueue = { observations += it; true },
            aggregator = PacketTrafficAggregator(),
            capturePolicy = PacketCapturePolicy(setOf("velocity.PluginMessagePacket"), setOf("serverprobe:debug"), 64),
            nowMs = { 123L },
        )
        val pairing = NettyPacketPairing(
            identity = NettyPacketIdentity("uuid", "玩家", "203.0.113.77"),
            platformId = "velocity",
            recorder = recorder,
        )
        pairing.decodedHandlerAvailable = true

        pairing.onInboundRaw(NettyRawPacketCapture(3, "hash", byteArrayOf(1, 2, 3), "velocity.raw.ingress.1"))
        pairing.onInboundPacket(PluginMessagePacket())

        assertEquals(1, observations.size)
        assertEquals(PacketDirection.INGRESS, observations.single().direction)
        assertEquals("velocity.PluginMessagePacket", observations.single().packetType)
        assertEquals("serverprobe:debug", observations.single().channel)
        assertNotNull(observations.single().payload.payloadBase64)
    }

    /** BungeeCord 解码器用 PacketWrapper 包装 PluginMessage 时，白名单频道仍应可用于受限载荷保存。 */
    @Test
    fun `BungeeCord PacketWrapper 中的白名单插件消息可配对`() {
        val observations = ArrayList<PacketForensicsObservation>()
        val recorder = NettyPacketForensicsRecorder(
            enqueue = { observations += it; true },
            aggregator = PacketTrafficAggregator(),
            capturePolicy = PacketCapturePolicy(setOf("bungee.PluginMessage"), setOf("serverprobe:test"), 64),
            nowMs = { 123L },
        )
        val pairing = NettyPacketPairing(
            identity = NettyPacketIdentity("uuid", "玩家", "203.0.113.77"),
            platformId = "bungee",
            recorder = recorder,
        )
        pairing.decodedHandlerAvailable = true

        pairing.onInboundRaw(NettyRawPacketCapture(3, "hash", byteArrayOf(1, 2, 3), "bungee.raw.ingress.1"))
        pairing.onInboundPacket(PacketWrapper(PluginMessage("serverprobe:test")))

        assertEquals(1, observations.size)
        assertEquals("bungee.PluginMessage", observations.single().packetType)
        assertEquals("serverprobe:test", observations.single().channel)
        assertNotNull(observations.single().payload.payloadBase64)
    }

    /** 普通解码包按类生成稳定类型名，且频道为空。 */
    @Test
    fun `普通解码包生成稳定类型名且无频道`() {
        val observations = ArrayList<PacketForensicsObservation>()
        val recorder = NettyPacketForensicsRecorder(
            enqueue = { observations += it; true },
            aggregator = PacketTrafficAggregator(),
            capturePolicy = PacketCapturePolicy(emptySet(), emptySet(), 64),
            nowMs = { 123L },
        )
        val pairing = NettyPacketPairing(
            identity = NettyPacketIdentity("uuid", "玩家", "203.0.113.77"),
            platformId = "velocity",
            recorder = recorder,
        )
        pairing.decodedHandlerAvailable = true

        pairing.onInboundRaw(NettyRawPacketCapture(2, "hash", byteArrayOf(1, 2), "velocity.raw.ingress.1"))
        pairing.onInboundPacket(PlainPacket())
        pairing.onInboundRaw(NettyRawPacketCapture(2, "hash", byteArrayOf(1, 2), "velocity.raw.ingress.1"))
        pairing.onInboundPacket(PlainPacket())

        assertEquals(2, observations.size)
        assertTrue(observations.all { it.packetType == "velocity.PlainPacket" && it.channel == null })
    }

    /** 取证关闭时流量聚合仍记录，但逐包观测对象不再构造与入队。 */
    @Test
    fun `取证关闭时跳过观测构造但仍记录流量聚合`() {
        val observations = ArrayList<PacketForensicsObservation>()
        val traffic = PacketTrafficAggregator()
        val recorder = NettyPacketForensicsRecorder(
            enqueue = { observations += it; true },
            aggregator = traffic,
            capturePolicy = PacketCapturePolicy(emptySet(), emptySet(), 64),
            detailCaptureActive = { false },
        )

        recorder.record(
            NettyPacketIdentity("uuid", "玩家", "203.0.113.77"),
            PacketDirection.INGRESS,
            "bungee.raw.ingress.5",
            null,
            NettyRawPacketCapture(4, "", ByteArray(0), "bungee.raw.ingress.5"),
        )

        assertTrue(observations.isEmpty())
        val report = traffic.snapshotAndReset(1_000)
        assertEquals(4, report.ingressBytesPerSecond)
        assertEquals(1, report.ingressPacketsPerSecond)
        assertEquals(mapOf("bungee.raw.ingress.5" to 1L), report.packetTypeCounts)
    }

    /** 取证关闭时代理端读取走轻量路径：保留长度与回退类型，摘要为空、载荷不复制。 */
    @Test
    fun `取证关闭时代理端读取降级为轻量捕获`() {
        val observations = ArrayList<PacketForensicsObservation>()
        val traffic = PacketTrafficAggregator()
        val channel = decodingChannel()
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = emptyList(),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = NettyPacketForensicsRecorder(
                enqueue = { observations += it; true },
                aggregator = traffic,
                capturePolicy = PacketCapturePolicy(emptySet(), emptySet(), 64),
            ),
            maxPayloadBytes = 64,
            payloadCaptureActive = { false },
        )

        assertTrue(registry.attach(channel, NettyPacketIdentity(null, "玩家", "203.0.113.77")))
        channel.writeInbound(Unpooled.wrappedBuffer(byteArrayOf(0x05, 1, 2, 3)))
        registry.detach(channel)
        channel.finishAndReleaseAll()

        // 读取后、卸载回退前即使写入器已经开启，也不能把轻量结果当作证据。
        assertTrue(observations.isEmpty())
        val report = traffic.snapshotAndReset(1_000)
        assertEquals(4, report.ingressBytesPerSecond)
        assertEquals(mapOf("bungee.raw.ingress.5" to 1L), report.packetTypeCounts)
    }

    /** 取证开启时代理端读取保留完整摘要。 */
    @Test
    fun `取证开启时代理端读取保留摘要`() {
        val observations = ArrayList<PacketForensicsObservation>()
        val channel = decodingChannel()
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = emptyList(),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = NettyPacketForensicsRecorder(
                enqueue = { observations += it; true },
                aggregator = PacketTrafficAggregator(),
                capturePolicy = PacketCapturePolicy(emptySet(), emptySet(), 64),
            ),
            maxPayloadBytes = 64,
        )

        assertTrue(registry.attach(channel, NettyPacketIdentity(null, "玩家", "203.0.113.77")))
        channel.writeInbound(Unpooled.wrappedBuffer(byteArrayOf(0x05, 1, 2, 3)))
        registry.detach(channel)
        channel.finishAndReleaseAll()

        val observation = observations.single()
        assertEquals("bungee.raw.ingress.5", observation.packetType)
        assertEquals(64, observation.payload.sha256.length)
    }

    @Test
    fun `反射回退读取分块也复用缓冲并按短尾计算完整摘要`() {
        val buffer = TrackingBuffer()
        val bytes = ByteArray(20_003) { it.toByte() }
        bytes[0] = 0x88.toByte()
        bytes[1] = 0x27
        buffer.writeByte(1).writeBytes(bytes).readerIndex(1)
        val records = mutableListOf<PacketForensicsObservation>()
        val channel = decodingChannel()
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "velocity",
            channelGetterPath = emptyList(),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = NettyPacketForensicsRecorder(
                enqueue = records::add,
                aggregator = PacketTrafficAggregator(),
                capturePolicy = PacketCapturePolicy(setOf("velocity.raw.ingress.5000"), emptySet(), 64),
            ),
            maxPayloadBytes = 1,
        )
        assertTrue(registry.attach(channel, NettyPacketIdentity(null, null, null)))
        channel.writeInbound(buffer)
        registry.detach(channel)
        channel.finishAndReleaseAll()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(digest, records.single().payload.sha256)
        assertEquals(1, buffer.targets.size)
        assertEquals("velocity.raw.ingress.5000", records.single().packetType)
        assertEquals(java.util.Base64.getEncoder().encodeToString(bytes.copyOf(1)), records.single().payload.payloadBase64)
    }

    class TrackingBuffer : io.netty.buffer.UnpooledHeapByteBuf(io.netty.buffer.UnpooledByteBufAllocator.DEFAULT, 32_768, 32_768) {
        val targets = mutableSetOf<ByteArray>()

        override fun getBytes(index: Int, dst: ByteArray, dstIndex: Int, length: Int): ByteBuf {
            targets += dst
            return super.getBytes(index, dst, dstIndex, length)
        }
    }

    /** 注入的直连读取器按取证开关分流到轻量读取与完整读取。 */
    @Test
    fun `注入读取器按取证开关分流到轻量与完整读取`() {
        val calls = ArrayList<String>()
        val reader = object : NettyByteBufReader {
            override fun read(
                message: Any,
                platformId: String,
                direction: PacketDirection,
                maxPayloadBytes: Int,
            ): NettyRawPacketCapture {
                calls += "read"
                return NettyRawPacketCapture(1, "hash", byteArrayOf(1), "$platformId.raw.${direction.name.lowercase()}.1")
            }

            override fun readLightweight(
                message: Any,
                platformId: String,
                direction: PacketDirection,
            ): NettyRawPacketCapture {
                calls += "lightweight"
                return NettyRawPacketCapture(1, "", ByteArray(0), "$platformId.raw.${direction.name.lowercase()}.1")
            }
        }
        var active = false
        val channel = decodingChannel()
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "velocity",
            channelGetterPath = emptyList(),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = recorder(),
            maxPayloadBytes = 64,
            byteBufReader = reader,
            payloadCaptureActive = { active },
        )

        assertTrue(registry.attach(channel, NettyPacketIdentity(null, "玩家", "203.0.113.77")))
        channel.writeInbound(Unpooled.wrappedBuffer(byteArrayOf(1)))
        active = true
        channel.writeInbound(Unpooled.wrappedBuffer(byteArrayOf(2)))
        registry.detach(channel)
        channel.finishAndReleaseAll()

        assertEquals(listOf("lightweight", "read"), calls)
    }

    /** 代理端身份提取只依赖稳定 getter，不与具体平台代理 API 耦合。 */
    @Test
    fun `代理身份读取完整IP`() {
        val identity = ReflectiveNettyPacketIdentity.resolve(FakePlayer(), "getUsername", "getRemoteAddress")

        assertEquals("00000000-0000-0000-0000-000000000001", identity.playerUuid)
        assertEquals("玩家", identity.playerName)
        assertEquals("203.0.113.77", identity.ip)
    }

    /** BungeeCord 的 UserConnection 通过 getCh 与 ChannelWrapper 的 getHandle 暴露真实 Channel。 */
    @Test
    fun `BungeeCord getter 链定位 ChannelWrapper 中的 Channel`() {
        val channel = embeddedChannel()

        attachViaGetterChain(BungeeConnectionWithGetter(BungeeChannelWrapper(channel)), channel)
    }

    /** 部分 BungeeCord 派生实现只保留 ch 字段，定位器应沿同名字段继续解析。 */
    @Test
    fun `BungeeCord 字段链定位 ChannelWrapper 中的 Channel`() {
        val channel = embeddedChannel()

        attachViaGetterChain(BungeeConnectionWithField(FieldOnlyChannelWrapper(channel)), channel)
    }

    /** BungeeCord 的 ChannelPipeline 同时提供 String 与 Class 重载，取证处理器必须使用 String 重载。 */
    @Test
    fun `BungeeCord ChannelPipeline 按名称安装并移除取证处理器`() {
        val channel = embeddedChannel()
        val connection = BungeeConnectionWithGetter(BungeeChannelWrapper(channel))
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = listOf("getCh", "getHandle"),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = recorder(),
            maxPayloadBytes = 64,
        )

        assertTrue(registry.attach(connection, NettyPacketIdentity(null, "玩家", "203.0.113.77")))
        assertEquals(3, channel.pipeline().names().count { it.startsWith("serverprobe-forensics-") })

        registry.detach(connection)

        assertEquals(0, channel.pipeline().names().count { it.startsWith("serverprobe-forensics-") })
    }

    /** 生产默认关闭取证调试日志，避免连接量大时产生无意义输出。 */
    @Test
    fun `取证调试输出默认关闭`() {
        var emitted = 0
        val debug = NettyForensicsDebugLogger({ false }) { emitted++ }

        debug.log("测试")

        assertEquals(0, emitted)
    }

    @Test
    fun `关闭调试不构造管线消息且热切换生效`() {
        var active = false
        var builds = 0
        val log = mutableListOf<String>()
        val logger = NettyForensicsDebugLogger({ active }) { log.add(it) }
        fun emit() = logger.log { builds++; "pipeline" }
        emit()
        assertEquals(0, builds)
        active = true
        emit()
        active = false
        emit()
        assertEquals(1, builds)
        assertEquals(listOf("pipeline"), log)
    }

    @Test
    fun `代理转服复用原连接身份且重新挂载会重新读取`() {
        val channel = embeddedChannel()
        val connection = BungeeConnectionWithGetter(BungeeChannelWrapper(channel))
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = listOf("getCh", "getHandle"),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = recorder(),
        )
        var lookups = 0
        val identity = {
            lookups++
            NettyPacketIdentity(null, "Example", "203.0.113.10")
        }
        repeat(5) { assertTrue(registry.attach(connection, identity)) }
        assertEquals(1, lookups)
        registry.detach(connection)
        assertTrue(registry.attach(connection, identity))
        assertEquals(2, lookups)
        registry.detachAll()
        assertEquals(0, channel.pipeline().names().count { it.startsWith("serverprobe-forensics-") })
    }

    /** 仅在显式 DEBUG 时输出接入与断连前的处理器存活状态，便于定位代理重建管线。 */
    @Test
    fun `代理取证调试输出处理器状态`() {
        val channel = embeddedChannel()
        val initial = channel.pipeline().names().toList()
        val snapshots = mutableListOf<List<String>>()
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = listOf("getCh", "getHandle"),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = recorder(),
            maxPayloadBytes = 64,
            // 每次诊断回调即时观察管线，区分接入前、接入后和拆除前。
            debug = NettyForensicsDebugLogger({ true }) { snapshots.add(channel.pipeline().names().toList()) },
        )
        val connection = BungeeConnectionWithGetter(BungeeChannelWrapper(channel))

        assertTrue(registry.attach(connection, NettyPacketIdentity(null, "玩家", "203.0.113.77")))
        val installed = channel.pipeline().names().toList()
        assertEquals(3, (installed - initial.toSet()).size)
        assertEquals(listOf(initial, installed), snapshots)
        snapshots.clear()
        registry.detach(connection)

        assertEquals(installed, snapshots.single(), "断连诊断必须在处理器移除前触发")
        assertEquals(initial, channel.pipeline().names())
    }

    /** 动态代理处理器必须把入站、出站及异常各自原样且仅一次传递给下一处理器。 */
    @Test
    fun `反射取证处理器不丢弃或重复转发 Netty 事件`() {
        val inboundTerminal = InboundTerminal()
        val outboundTerminal = OutboundTerminal()
        val channel = EmbeddedChannel()
        channel.pipeline().addLast("packet-decoder", ChannelDuplexHandler())
        channel.pipeline().addLast("packet-encoder", ChannelDuplexHandler())
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = emptyList(),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = recorder(),
            maxPayloadBytes = 64,
        )

        assertTrue(registry.attach(channel, NettyPacketIdentity(null, "玩家", "203.0.113.77")))
        channel.pipeline().addFirst("outbound-terminal", outboundTerminal)
        channel.pipeline().addLast("inbound-terminal", inboundTerminal)
        val inbound = Unpooled.wrappedBuffer(byteArrayOf(1, 2, 3))
        val outbound = Unpooled.wrappedBuffer(byteArrayOf(4, 5, 6))
        val failure = IllegalStateException("测试异常")

        assertTrue(channel.writeInbound(inbound))
        assertTrue(channel.writeOutbound(outbound))
        channel.pipeline().fireExceptionCaught(failure)

        assertEquals(1, inboundTerminal.messages)
        assertSame(inbound, channel.readInbound<Any>())
        assertEquals(1, outboundTerminal.messages)
        assertSame(outbound, channel.readOutbound<Any>())
        assertSame(failure, inboundTerminal.failure)
        inbound.release()
        outbound.release()
        channel.finishAndReleaseAll()
    }

    @Test
    fun `代理关闭时只识别包装内类型且跨开关配对不补录明细`() {
        val traffic = PacketTrafficAggregator()
        val records = mutableListOf<PacketForensicsObservation>()
        var active = false
        val recorder = NettyPacketForensicsRecorder(
            enqueue = records::add,
            aggregator = traffic,
            capturePolicy = PacketCapturePolicy(setOf("bungee.PluginMessage"), setOf("probe:yes"), 64),
            detailCaptureActive = { active },
        )
        val pairing = NettyPacketPairing(NettyPacketIdentity(null, null, null), "bungee", recorder)
        pairing.decodedHandlerAvailable = true
        val full = NettyRawPacketCapture(2, "hash", byteArrayOf(1, 2), "fallback")
        val light = full.copy(sha256 = "", candidatePayload = byteArrayOf())
        val allowed = PluginMessage("probe:yes")
        pairing.onInboundRaw(full)
        pairing.onInboundPacket(PacketWrapper(allowed))
        pairing.onInboundRaw(light)
        pairing.onOutboundPacket(PacketWrapper(allowed))
        active = true
        pairing.onInboundPacket(PacketWrapper(allowed))
        pairing.onOutboundRaw(full)
        pairing.onInboundRaw(light)
        pairing.flush()
        assertEquals(0, allowed.reads)
        assertTrue(records.isEmpty())

        pairing.onInboundRaw(full)
        pairing.onInboundPacket(PacketWrapper(allowed))
        pairing.onOutboundPacket(PacketWrapper(PluginMessage("probe:no")))
        pairing.onOutboundRaw(full)
        assertEquals(listOf("probe:yes", "probe:no"), records.map { it.channel })
        assertNotNull(records.first().payload.payloadBase64)
        assertNull(records.last().payload.payloadBase64)
        val report = traffic.snapshotAndReset(1_000)
        assertEquals(mapOf("bungee.PluginMessage" to 5L, "fallback" to 1L), report.packetTypeCounts)
        assertEquals(8, report.ingressBytesPerSecond)
        assertEquals(4, report.egressBytesPerSecond)
    }

    /** 模拟 Velocity 已解码插件消息；val 属性在 JVM 上即 getChannel() 读取器，供反射按名调用。 */
    private class PluginMessagePacket {
        val channel: String = "serverprobe:debug"
    }

    /** 模拟普通已解码包：类名不含 PluginMessage/CustomPayload，频道应为空。 */
    private class PlainPacket

    class PacketWrapper(@JvmField val packet: PluginMessage)

    class PluginMessage(private val tag: String) {
        var reads = 0

        fun getTag(): String {
            reads++
            return tag
        }
    }

    /** 模拟代理公开玩家对象；val 属性在 JVM 上即 getXxx() 读取器，供反射按名调用。 */
    private class FakePlayer {
        val uniqueId: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")

        val username: String = "玩家"

        val remoteAddress: InetSocketAddress = InetSocketAddress("203.0.113.77", 25565)
    }

    /**
     * 用真实接入路径验证 Channel 定位：定位到的那个 Channel 上必须真的装上了取证处理器。
     *
     * <p>早先这里是反射调内部的 `ReflectiveNettyChannelLocator.find` 再 `assertSame`。
     * 但对外契约不是“能返回同一个对象”，而是“能不能在这条连接上装处理器”——
     * 定位错了 Channel，接入就失败，这里直接看得见。</p>
     */
    private fun attachViaGetterChain(connection: Any, channel: EmbeddedChannel) {
        val registry = ReflectiveNettyForensicsRegistry(
            platformId = "bungee",
            channelGetterPath = listOf("getCh", "getHandle"),
            decoderHandlerName = "packet-decoder",
            encoderHandlerName = "packet-encoder",
            recorder = recorder(),
            maxPayloadBytes = 64,
        )

        assertTrue(
            registry.attach(connection, NettyPacketIdentity(null, "玩家", "203.0.113.77")),
            "应能沿 getter/字段链定位到 Channel 并接入",
        )
        assertEquals(
            3,
            channel.pipeline().names().count { it.startsWith("serverprobe-forensics-") },
            "定位到的必须是这条连接自己的 Channel，处理器实际=${channel.pipeline().names()}",
        )
    }

    private class BungeeConnectionWithGetter(private val ch: BungeeChannelWrapper) {
        fun getCh(): BungeeChannelWrapper = ch
    }

    private class BungeeConnectionWithField(private val ch: FieldOnlyChannelWrapper)

    private class BungeeChannelWrapper(private val handle: EmbeddedChannel) {
        fun getHandle(): EmbeddedChannel = handle
    }

    private class FieldOnlyChannelWrapper(private val ch: EmbeddedChannel)

    private fun recorder(): NettyPacketForensicsRecorder = NettyPacketForensicsRecorder(
        enqueue = { true },
        aggregator = PacketTrafficAggregator(),
        capturePolicy = PacketCapturePolicy(emptySet(), emptySet(), 64),
    )

    private fun embeddedChannel(): EmbeddedChannel = EmbeddedChannel().also { channel ->
        channel.pipeline().addLast("packet-decoder", ChannelDuplexHandler())
        channel.pipeline().addLast("packet-encoder", ChannelDuplexHandler())
    }

    /** 模拟真实解码器消费原始 ByteBuf 而不再向后转发，避免裸字节被误当作已解码包配对。 */
    private fun decodingChannel(): EmbeddedChannel {
        val channel = EmbeddedChannel()
        channel.pipeline().addLast("packet-decoder", object : ChannelInboundHandlerAdapter() {
            override fun channelRead(context: ChannelHandlerContext, msg: Any) {
                if (msg is ByteBuf) msg.release()
            }
        })
        channel.pipeline().addLast("packet-encoder", ChannelDuplexHandler())
        return channel
    }

    private class InboundTerminal : ChannelInboundHandlerAdapter() {
        var messages = 0
        var failure: Throwable? = null

        override fun channelRead(context: ChannelHandlerContext, message: Any) {
            messages++
            context.fireChannelRead(message)
        }

        override fun exceptionCaught(context: ChannelHandlerContext, cause: Throwable) {
            failure = cause
        }
    }

    private class OutboundTerminal : ChannelOutboundHandlerAdapter() {
        var messages = 0

        override fun write(context: ChannelHandlerContext, message: Any, promise: io.netty.channel.ChannelPromise) {
            messages++
            context.write(message, promise)
        }
    }
}
