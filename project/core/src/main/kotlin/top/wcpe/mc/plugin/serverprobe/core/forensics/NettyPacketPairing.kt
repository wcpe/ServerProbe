package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/** 解码包与原始字节按 EventLoop 顺序配对，溢出或卸载时降级为原始类型。 */
open class NettyPacketPairing @JvmOverloads constructor(
    private val identity: NettyPacketIdentity,
    private val platformId: String,
    private val recorder: NettyPacketForensicsRecorder,
    private val payloadCaptureActive: () -> Boolean = { true },
    private val resolveChannel: (Any) -> String? = ReflectivePluginMessageChannel::resolve,
) {

    private val types = PacketTypes.forPlatform(platformId)
    private val outboundPackets = ArrayDeque<NettyPacketMetadata>()

    // 入站在解码前只能保存原始信息。轻量与完整包共用一个有界 FIFO，热切换时也不会错配。
    private val lengths = IntArray(MAX_PENDING_PACKETS)
    private val fallbacks = arrayOfNulls<String>(MAX_PENDING_PACKETS)
    private val captures = arrayOfNulls<NettyRawPacketCapture>(MAX_PENDING_PACKETS)
    private var head = 0
    private var size = 0

    /** 解码处理器未安装时按原始类型立即计数。 */
    var decodedHandlerAvailable: Boolean = false

    fun onInboundRaw(raw: NettyRawPacketCapture) {
        enqueueInbound(raw.originalLength, raw.fallbackPacketType, raw.takeIf { it.sha256.isNotEmpty() })
    }

    fun onInboundPacket(packet: Any) {
        if (size > 0) consumeInbound(packet)
    }

    /** 常规出站已经解码，连 VarInt 头部也无需读取。 */
    internal fun recordDecodedOutbound(length: Int): Boolean {
        val metadata = outboundPackets.pollFirst() ?: return false
        recorder.recordTraffic(identity, PacketDirection.EGRESS, metadata.packetType, length)
        return true
    }

    internal fun recordLightweight(direction: PacketDirection, length: Int, packetId: Int?) {
        val fallback = NettyFallbackPacketTypes.of(platformId, direction, packetId)
        if (direction == PacketDirection.INGRESS) enqueueInbound(length, fallback, null)
        else recorder.recordTraffic(identity, direction, fallback, length)
    }

    private fun enqueueInbound(length: Int, fallback: String, capture: NettyRawPacketCapture?) {
        if (!decodedHandlerAvailable) {
            recordFallback(PacketDirection.INGRESS, length, fallback, capture)
            return
        }
        if (size == MAX_PENDING_PACKETS) consumeInbound(null)
        val tail = (head + size) % MAX_PENDING_PACKETS
        lengths[tail] = length
        fallbacks[tail] = fallback
        captures[tail] = capture
        size++
    }

    /** 在进入回调前释放引用。缺少解码包时仍按原始类型结算，空摘要永不补录。 */
    private fun consumeInbound(packet: Any?) {
        val length = lengths[head]
        val fallback = checkNotNull(fallbacks[head])
        val raw = captures[head]
        fallbacks[head] = null
        captures[head] = null
        head = (head + 1) % MAX_PENDING_PACKETS
        size--
        val direction = PacketDirection.INGRESS
        if (packet == null) return recordFallback(direction, length, fallback, raw)
        val metadata = types.resolve(packet, raw != null && recorder.canCaptureDetails(), resolveChannel)
        record(direction, metadata, length, raw)
    }

    /** 解码时未开启明细的包，即使编码时已开启，也不补取频道或补录载荷。 */
    fun onOutboundPacket(packet: Any) {
        if (!decodedHandlerAvailable) return
        if (outboundPackets.size >= MAX_PENDING_PACKETS) outboundPackets.removeFirst()
        val details = payloadCaptureActive() && recorder.canCaptureDetails()
        outboundPackets.addLast(types.resolve(packet, details, resolveChannel))
    }

    fun onOutboundRaw(raw: NettyRawPacketCapture) {
        val metadata = outboundPackets.pollFirst()
        val direction = PacketDirection.EGRESS
        if (metadata == null) recordFallback(direction, raw.originalLength, raw.fallbackPacketType, raw)
        else record(direction, metadata, raw.originalLength, raw)
    }

    fun flush() {
        while (size > 0) consumeInbound(null)
        outboundPackets.clear()
    }

    private fun record(direction: PacketDirection, metadata: NettyPacketMetadata, length: Int, raw: NettyRawPacketCapture?) {
        if (metadata.detailReady && raw != null) {
            recorder.record(identity, direction, metadata.packetType, metadata.channel, raw)
        } else {
            recorder.recordTraffic(identity, direction, metadata.packetType, length)
        }
    }

    private fun recordFallback(direction: PacketDirection, length: Int, fallback: String, raw: NettyRawPacketCapture?) {
        if (raw == null) recorder.recordTraffic(identity, direction, fallback, length)
        else recorder.record(identity, direction, fallback, null, raw)
    }

    private companion object {
        private const val MAX_PENDING_PACKETS = 32
    }
}

/** 每个连接在接入时选定平台表，逐包只按实际类查找一次。频道和值始终取当前实例。 */
private class PacketTypes(private val platformId: String) : ClassValue<PacketTypes.PacketClass>() {
    class PacketClass(platform: String, type: Class<*>) {
        private val name = simpleNameOfType(type)
        val trafficOnly = NettyPacketMetadata("$platform.$name", null, false)
        val plain = if (isPluginMessageName(name)) null else trafficOnly.copy(detailReady = true)
        val isPluginMessage = name == "PluginMessage"
        val wrapperField = if (platform == "bungee" && name == "PacketWrapper") {
            runCatching { type.getField("packet") }.getOrNull()
        } else null
    }

    override fun computeValue(type: Class<*>): PacketClass = PacketClass(platformId, type)

    fun resolve(packet: Any, details: Boolean, channel: (Any) -> String?): NettyPacketMetadata {
        var decoded = packet
        var type = get(packet.javaClass)
        // Bungee 仅对包装内明确的 PluginMessage 改名，关闭明细时仍保持相同计数口径。
        val field = type.wrapperField
        if (field != null) {
            val nested = runCatching { field.get(packet) }.getOrNull()
            if (nested != null) {
                val inner = get(nested.javaClass)
                if (inner.isPluginMessage) {
                    decoded = nested
                    type = inner
                }
            }
        }
        if (!details) return type.trafficOnly
        return type.plain ?: NettyPacketMetadata(type.trafficOnly.packetType, channel(decoded), true)
    }

    companion object {
        private val platforms = ConcurrentHashMap<String, PacketTypes>()
        fun forPlatform(platform: String): PacketTypes = platforms.getOrPut(platform) { PacketTypes(platform) }
    }
}

private data class NettyPacketMetadata(val packetType: String, val channel: String?, val detailReady: Boolean)
