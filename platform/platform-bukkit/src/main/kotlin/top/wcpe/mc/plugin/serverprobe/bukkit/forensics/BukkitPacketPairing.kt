package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** 解码包与原始字节间的 EventLoop 内顺序关联。 */
internal class BukkitPacketPairing(
    private val identity: BukkitPacketIdentity,
    private val recorder: BukkitPacketForensicsRecorder,
) {

    private val inboundRaw = ArrayDeque<RawPacketCapture>()
    private val outboundPacket = ArrayDeque<PacketMetadata>()

    /** 解码处理器是否已成功接入，失败时原始包立即按回退类型入队。 */
    var decodedHandlerAvailable: Boolean = false

    /** 入站原始字节先于解码包到达。 */
    fun onInboundRaw(raw: RawPacketCapture) {
        if (!decodedHandlerAvailable) return recordFallback(PacketDirection.INGRESS, raw)
        offerInbound(raw)
    }

    /** 入站解码包与最早待关联原始字节按 Netty 顺序配对。 */
    fun onInboundPacket(packet: Any) {
        val raw = inboundRaw.pollFirst() ?: return
        record(PacketDirection.INGRESS, PacketMetadata.from(packet), raw)
    }

    /** 出站解码包先于编码后的原始字节到达。 */
    fun onOutboundPacket(packet: Any) {
        if (!decodedHandlerAvailable) return
        if (outboundPacket.size >= MAX_PENDING_PACKETS) outboundPacket.removeFirst()
        outboundPacket.addLast(PacketMetadata.from(packet))
    }

    /** 出站原始字节与最早待关联解码包按 Netty 顺序配对。 */
    fun onOutboundRaw(raw: RawPacketCapture) {
        val metadata = outboundPacket.pollFirst()
        if (metadata == null) recordFallback(PacketDirection.EGRESS, raw) else record(PacketDirection.EGRESS, metadata, raw)
    }

    /** 卸载时将尚未匹配的入站字节按回退类型保留，避免连接末尾丢失证据。 */
    fun flush() {
        while (inboundRaw.isNotEmpty()) recordFallback(PacketDirection.INGRESS, inboundRaw.removeFirst())
        outboundPacket.clear()
    }

    private fun offerInbound(raw: RawPacketCapture) {
        if (inboundRaw.size >= MAX_PENDING_PACKETS) recordFallback(PacketDirection.INGRESS, inboundRaw.removeFirst())
        inboundRaw.addLast(raw)
    }

    private fun record(direction: PacketDirection, metadata: PacketMetadata, raw: RawPacketCapture) {
        recorder.record(identity, direction, metadata.packetType, metadata.channel, raw)
    }

    private fun recordFallback(direction: PacketDirection, raw: RawPacketCapture) {
        recorder.record(identity, direction, raw.fallbackPacketType, null, raw)
    }

    private companion object {
        private const val MAX_PENDING_PACKETS = 32
    }
}

/** 解码包的稳定展示名称及 Plugin Message 频道。 */
private data class PacketMetadata(val packetType: String, val channel: String?) {

    companion object {
        /** simpleName 按类缓存：每包重复做字符串截取在包洪流下是实测热点。 */
        private val SIMPLE_NAME_CACHE = java.util.concurrent.ConcurrentHashMap<Class<*>, String>()

        private fun simpleNameOf(type: Class<*>): String =
            SIMPLE_NAME_CACHE.getOrPut(type) { type.simpleName.ifEmpty { type.name.substringAfterLast('.') } }

        fun from(packet: Any): PacketMetadata {
            val type = packet.javaClass
            val simpleName = simpleNameOf(type)
            // 非插件消息包的元数据完全由类决定（频道恒 null），逐包拼字符串/构造对象
            // 在包洪流下是实测热点（JFR 采样 75s 窗口 ~10GB）；类在进程内不可变，可安全缓存。
            if (!isPluginMessageName(simpleName)) {
                return PLAIN_METADATA_CACHE.getOrPut(type) { PacketMetadata("bukkit.$simpleName", null) }
            }
            val channel = PluginMessageChannel.resolve(packet)
            return PacketMetadata("bukkit.$simpleName", channel)
        }

        /** 非插件消息包的元数据按类缓存：包类型字符串与空频道完全由类决定。 */
        private val PLAIN_METADATA_CACHE = java.util.concurrent.ConcurrentHashMap<Class<*>, PacketMetadata>()
    }
}

/** 以跨版本反射提取 Plugin Message 频道；无法提取时使用不可白名单的明确标记。 */
private val SIMPLE_NAME_CACHE_SHARED = java.util.concurrent.ConcurrentHashMap<Class<*>, String>()

private fun simpleNameOfType(type: Class<*>): String =
    SIMPLE_NAME_CACHE_SHARED.getOrPut(type) { type.simpleName.ifEmpty { type.name.substringAfterLast('.') } }

/** 类名是否疑似插件消息包；只依赖类名，可安全用于按类缓存分流。 */
private fun isPluginMessageName(simpleName: String): Boolean =
    simpleName.contains("CustomPayload", ignoreCase = true) || simpleName.contains("PluginMessage", ignoreCase = true)

internal object PluginMessageChannel {

    fun resolve(packet: Any): String? {
        val potentialPluginMessage = isPluginMessage(simpleNameOfType(packet.javaClass))
        if (!potentialPluginMessage) return null
        val channel = directChannel(packet) ?: stringField(packet) ?: nestedPayloadChannel(packet)
        return channel ?: if (potentialPluginMessage) UNRESOLVED_CHANNEL else null
    }

    private fun directChannel(packet: Any): String? = invokeNamed(packet, CHANNEL_METHOD_NAMES)

    private fun nestedPayloadChannel(packet: Any): String? = payloads(packet)
        .mapNotNull(::identifierChannel)
        .firstOrNull()

    private fun payloads(packet: Any): Sequence<Any> = sequence {
        val namedPayload = invokeObjectNamed(packet, PAYLOAD_METHOD_NAMES)
        if (namedPayload != null) yield(namedPayload)
        objectFields(packet).forEach { payload -> yield(payload) }
    }

    private fun identifierChannel(payload: Any): String? = invokeNamed(payload, CHANNEL_METHOD_NAMES + IDENTIFIER_METHOD_NAMES)
        ?.takeIf(::isChannelIdentifier)
        ?: objectFields(payload).map(Any::toString).firstOrNull(::isChannelIdentifier)

    // 以下反射查找全部按类缓存:packet 的类在进程内不可变,字段/方法解析结果同样不变,
    // 而 Plugin Message 是每包必经路径,全层级重扫是热路径浪费(反射查找必须缓存的硬规则)。
    // 值对象本身仍逐包读取,缓存的只是类级 lookup 结果。

    private fun objectFields(target: Any): Sequence<Any> = objectFieldsOf(target.javaClass)
        .asSequence()
        .mapNotNull { field -> runCatching { field.get(target) }.getOrNull() }

    private fun objectFieldsOf(type: Class<*>): List<Field> = objectFieldsCache.computeIfAbsent(type) { key ->
        generateSequence(key) { it.superclass }
            .flatMap { current -> current.declaredFields.asSequence() }
            .filterNot { field -> Modifier.isStatic(field.modifiers) || field.type.isPrimitive }
            .onEach { field -> runCatching { field.isAccessible = true } }
            .toList()
    }

    private fun isChannelIdentifier(value: String): Boolean = CHANNEL_IDENTIFIER.matches(value)

    private fun stringField(packet: Any): String? = stringFieldOf(packet.javaClass)
        .map { field -> runCatching { field.get(packet) as? String }.getOrNull() }
        .orElse(null)
        ?.takeIf(String::isNotBlank)

    private fun stringFieldOf(type: Class<*>): Optional<Field> = stringFieldCache.computeIfAbsent(type) { key ->
        Optional.ofNullable(
            generateSequence(key) { it.superclass }
                .flatMap { current -> current.declaredFields.asSequence() }
                .firstOrNull { field -> field.type == String::class.java }
                ?.also { field -> runCatching { field.isAccessible = true } },
        )
    }

    private fun invokeNamed(target: Any, names: Set<String>): String? = invokeObjectNamed(target, names)
        ?.toString()
        ?.takeIf(String::isNotBlank)

    private fun invokeObjectNamed(target: Any, names: Set<String>): Any? = methodOf(target.javaClass, names)
        .map { method -> runCatching { method.invoke(target) }.getOrNull() }
        .orElse(null)

    private fun methodOf(type: Class<*>, names: Set<String>): Optional<Method> =
        methodCache.computeIfAbsent(MethodKey(type, names)) { key ->
            Optional.ofNullable(
                key.type.methods.firstOrNull { method -> method.name in key.names && method.parameterTypes.isEmpty() },
            )
        }

    private data class MethodKey(val type: Class<*>, val names: Set<String>)

    private val methodCache = ConcurrentHashMap<MethodKey, Optional<Method>>()
    private val objectFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val stringFieldCache = ConcurrentHashMap<Class<*>, Optional<Field>>()

    private fun isPluginMessage(simpleName: String): Boolean = isPluginMessageName(simpleName)

    private const val UNRESOLVED_CHANNEL = "<未解析插件频道>"
    private val CHANNEL_IDENTIFIER = Regex("[a-z0-9_.-]+:[a-z0-9_./-]+")
    private val CHANNEL_METHOD_NAMES = setOf("getChannel", "channel", "a")
    private val PAYLOAD_METHOD_NAMES = setOf("getPayload", "payload")
    private val IDENTIFIER_METHOD_NAMES = setOf("getId", "id")
}
