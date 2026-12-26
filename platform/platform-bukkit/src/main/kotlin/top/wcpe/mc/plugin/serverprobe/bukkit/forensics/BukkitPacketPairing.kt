package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyPacketPairing
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** 复用双向配对及开关判定，只在需要明细时调用平台专有的频道解析。 */
internal class BukkitPacketPairing(
    identity: BukkitPacketIdentity,
    recorder: BukkitPacketForensicsRecorder,
    payloadCaptureActive: () -> Boolean = { true },
) : NettyPacketPairing(identity, "bukkit", recorder, payloadCaptureActive, PluginMessageChannel::resolve)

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

    private fun identifierChannel(payload: Any): String? = invokeNamed(payload, IDENTIFIER_METHOD_NAMES)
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
    private val IDENTIFIER_METHOD_NAMES = CHANNEL_METHOD_NAMES + setOf("getId", "id")
}
