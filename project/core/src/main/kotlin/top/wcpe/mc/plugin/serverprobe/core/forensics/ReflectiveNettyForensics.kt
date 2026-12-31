package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 代理连接在登录后可取得的稳定身份信息，不再回调平台 API。 */
data class NettyPacketIdentity(
    val playerUuid: String?,
    val playerName: String?,
    val ip: String?,
) {
    /** 连接级预计算，逐包计数不再解析地址；原文仅供明细入队使用。 */
    internal val maskedIp = ip?.let(IpMasker::mask)
}

/** 原始字节的有界摘要，完整 ByteBuf 不会离开 Netty EventLoop。 */
data class NettyRawPacketCapture(
    val originalLength: Int,
    val sha256: String,
    val candidatePayload: ByteArray,
    val fallbackPacketType: String,
)

/** 代理取证诊断仅在显式开启 DEBUG 后输出，避免生产环境按连接刷屏。 */
class NettyForensicsDebugLogger(
    private val enabled: () -> Boolean,
    private val output: (String) -> Unit,
) {

    fun log(message: String) {
        if (enabled()) output(message)
    }

    /** 先读热开关，再枚举管线。关闭调试时不为日志查询 Netty 处理器。 */
    internal inline fun log(message: () -> String) {
        if (enabled()) output(message())
    }
}

/** Netty EventLoop 侧仅完成聚合和入队的取证写入器。 */
class NettyPacketForensicsRecorder(
    private val enqueue: (PacketForensicsObservation) -> Boolean,
    private val aggregator: PacketTrafficAggregator,
    private val capturePolicy: () -> PacketCapturePolicy,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val detailCaptureActive: () -> Boolean = { true },
) {

    /** 固定策略的调用方保留原有构造方式。 */
    constructor(
        enqueue: (PacketForensicsObservation) -> Boolean,
        aggregator: PacketTrafficAggregator,
        capturePolicy: PacketCapturePolicy,
        nowMs: () -> Long = System::currentTimeMillis,
        detailCaptureActive: () -> Boolean = { true },
    ) : this(enqueue, aggregator, { capturePolicy }, nowMs, detailCaptureActive)

    /** 读取原始包时就限制候选字节数，实际入队前再以最新白名单和上限裁决。 */
    val maxPayloadBytes: Int get() = capturePolicy().maxPayloadBytes

    /** 只允许明细开启时读取当前实例的频道。 */
    internal fun canCaptureDetails(): Boolean = detailCaptureActive()

    /** 轻量统计只需要长度，无需构造一次性的原始包。 */
    internal fun recordTraffic(identity: NettyPacketIdentity, direction: PacketDirection, packetType: String, length: Int) {
        aggregator.recordMasked(direction, packetType, length, identity.maskedIp)
    }

    /** 写入已完成类型关联的原始包，不执行磁盘 IO。 */
    fun record(
        identity: NettyPacketIdentity,
        direction: PacketDirection,
        packetType: String,
        channel: String?,
        raw: NettyRawPacketCapture,
    ) {
        recordTraffic(identity, direction, packetType, raw.originalLength)
        // 轻量读取可能在关闭期间发生，即便到配对、溢出或卸载时已重新开启，也不能补录空摘要。
        if (raw.sha256.isEmpty() || !detailCaptureActive()) return
        enqueue(
            PacketForensicsObservation(
                capturedAtMs = nowMs(),
                direction = direction,
                playerUuid = identity.playerUuid,
                playerName = identity.playerName,
                ip = identity.ip,
                packetType = packetType,
                channel = channel,
                payload = capturePolicy().capture(
                    packetType,
                    channel,
                    raw.originalLength,
                    raw.sha256,
                    raw.candidatePayload,
                ),
            ),
        )
    }
}

/**
 * 取证处理器工厂：把「创建 Channel 处理器」这一步从反射里解耦出来。
 *
 * 平台模块（各自 `compileOnly` Netty）可实现为直连 `ChannelDuplexHandler`，
 * 让每个数据包的处理走静态派发而非反射转发。
 *
 * 未提供时 [ReflectiveNettyForensicsRegistry] 退回 Proxy + 反射（历史行为）。
 */
fun interface NettyForensicsHandlerFactory {

    /**
     * 创建一个取证处理器实例。
     *
     * @param inbound 入站消息回调。
     * @param outbound 出站消息回调。
     * @param onRemoved 处理器被移除时的回调（可为 null）。
     */
    fun create(inbound: (Any) -> Unit, outbound: (Any) -> Unit, onRemoved: (() -> Unit)?): Any?
}

@Suppress("LongParameterList") // 构造参数是平台装配的配置项；收进对象反而让调用方更难对照
class ReflectiveNettyForensicsRegistry(
    private val platformId: String,
    private val channelGetterPath: List<String>,
    private val decoderHandlerName: String,
    private val encoderHandlerName: String,
    private val recorder: NettyPacketForensicsRecorder,
    private val maxPayloadBytes: Int = Int.MAX_VALUE,
    private val debug: NettyForensicsDebugLogger? = null,
    /**
     * 处理器工厂；为空时退回 Proxy + 反射转发（历史行为）。
     *
     * 平台模块（Bukkit/Bungee/Velocity）可注入**直连 Netty** 的实现：直接继承
     * `ChannelDuplexHandler`，`super.channelRead/ write` 由 JIT 内联。
     * 反射转发在热路径上每包都要查方法、比类型、复制参数数组，开销可观。
     */
    private val handlerFactory: NettyForensicsHandlerFactory? = null,
    /**
     * 字节读取器；为空时退回 [ReflectiveNettyByteBufReader]（优化后的反射路径）。
     *
     * 平台模块可注入直连 `ByteBuf` 的实现，省掉每包三次 `Method.invoke`。
     */
    private val byteBufReader: NettyByteBufReader? = null,
    /**
     * 取证存储是否活动：关闭时逐包明细不会入队，原始字节改走只取长度与
     * 回退类型判别的轻量路径；流量聚合与包类型配对语义不变。
     */
    private val payloadCaptureActive: () -> Boolean = { true },
) {

    private val attached = ConcurrentHashMap<Any, AttachedChannel>()
    private val sequence = AtomicLong()

    /** 将当前连接的双向处理器接入代理 Channel；重复调用保持幂等。 */
    fun attach(connection: Any, identity: NettyPacketIdentity): Boolean = attach(connection) { identity }

    /** 转服时优先检查已有管线，仅在初次安装或管线被替换后重新解析连接身份。 */
    fun attach(connection: Any, identity: () -> NettyPacketIdentity): Boolean {
        val channel = ReflectiveNettyChannelLocator.find(connection, channelGetterPath) ?: return false
        attached[channel]?.takeIf { it.isInstalled() }?.let { return true }
        attached.remove(channel)?.remove()
        return createAttachment(channel, identity())?.let { attachment ->
            attached.putIfAbsent(channel, attachment)?.let { attachment.remove(); true } ?: run {
                attachment.logStatus("接入后")
                true
            }
        } ?: false
    }

    /** 移除一条连接上的全部处理器；连接已关闭时同样安全。 */
    fun detach(connection: Any) {
        ReflectiveNettyChannelLocator.find(connection, channelGetterPath)?.let { channel ->
            attached.remove(channel)?.also {
                it.logStatus("断连前")
                it.remove()
            }
        }
    }

    /** 插件卸载时移除所有已接入连接。 */
    fun detachAll() {
        attached.entries.toList().forEach { (channel, attachment) ->
            if (attached.remove(channel, attachment)) attachment.remove()
        }
    }

    private fun createAttachment(channel: Any, identity: NettyPacketIdentity): AttachedChannel? {
        val pipeline = ReflectiveNettyPipeline.create(channel) ?: return null
        val connectionDebug = ConnectionDebugLogger(debug)
        connectionDebug.pipeline(pipeline)
        val pairing = NettyPacketPairing(identity, platformId, recorder, payloadCaptureActive)
        val names = HandlerNames(sequence.incrementAndGet())
        // 有直连工厂时优先用它：反射转发每包都要查方法比类型，是热路径上的固定开销。
        val make: (inbound: (Any) -> Unit, outbound: (Any) -> Unit, onRemoved: (() -> Unit)?) -> Any? =
            handlerFactory?.let { factory ->
                { inbound, outbound, onRemoved -> factory.create(inbound, outbound, onRemoved) }
            } ?: { inbound, outbound, onRemoved -> pipeline.createHandler(inbound, outbound, onRemoved) }
        val decoded = make(pairing::onInboundPacket, pairing::onOutboundPacket, null) ?: return null
        val inboundRaw = make(
            { message ->
                connectionDebug.inbound(message, pipeline, names)
                capture(message, PacketDirection.INGRESS, pairing)
            },
            {},
            pairing::flush,
        ) ?: return null
        val outboundRaw = make(
            {},
            { message ->
                connectionDebug.outbound(message, pipeline, names)
                capture(message, PacketDirection.EGRESS, pairing)
            },
            null,
        ) ?: return null
        // 解码处理器必须位于编码器之后：入站可收到解码包，出站则先于编码器收到原始包对象。
        pairing.decodedHandlerAvailable = pipeline.addAfter(encoderHandlerName, names.decoded, decoded)
        val inboundAdded = pipeline.addBefore(decoderHandlerName, names.inboundRaw, inboundRaw)
        val outboundAdded = pipeline.addBefore(encoderHandlerName, names.outboundRaw, outboundRaw)
        if (!inboundAdded && !outboundAdded) {
            pipeline.remove(names.all())
            return null
        }
        return AttachedChannel(pipeline, names, debug)
    }

    private fun capture(message: Any, direction: PacketDirection, pairing: NettyPacketPairing) {
        val raw = runCatching {
            val reader = byteBufReader
            when {
                payloadCaptureActive() -> {
                    val limit = minOf(maxPayloadBytes, recorder.maxPayloadBytes)
                    if (reader != null) reader.read(message, platformId, direction, limit)
                    else ReflectiveNettyByteBufReader.read(message, platformId, direction, limit)
                }
                reader is DirectNettyByteBufReader -> return reader.recordLightweight(message, direction, pairing)
                reader == null -> return ReflectiveNettyByteBufReader.recordLightweight(message, direction, pairing)
                else -> reader.readLightweight(message, platformId, direction)
            }
        }.getOrNull() ?: return
        if (direction == PacketDirection.INGRESS) pairing.onInboundRaw(raw) else pairing.onOutboundRaw(raw)
    }

    /** 每条连接使用唯一名称，避免与旧实例或其他插件发生冲突。 */
    private data class HandlerNames(private val id: Long) {
        val decoded = "serverprobe-forensics-decoded-$id"
        val inboundRaw = "serverprobe-forensics-inbound-$id"
        val outboundRaw = "serverprobe-forensics-outbound-$id"

        fun all(): List<String> = listOf(decoded, inboundRaw, outboundRaw)
    }

    /** 每条连接只输出一次管线和每个方向的消息类名，不含载荷或身份数据。 */
    private class ConnectionDebugLogger(private val debug: NettyForensicsDebugLogger?) {
        private var inboundLogged = false
        private var outboundLogged = false

        fun pipeline(pipeline: ReflectiveNettyPipeline) {
            debug?.log { "代理连接 Netty 管线处理器顺序：${pipeline.names().joinToString(",")}" }
        }

        fun inbound(message: Any, pipeline: ReflectiveNettyPipeline, names: HandlerNames) {
            if (!inboundLogged) logStatus(pipeline, names, "首个入站消息前")
            if (!inboundLogged) debug?.log { "代理连接入站消息类型：${message.javaClass.name}" }
            inboundLogged = true
        }

        fun outbound(message: Any, pipeline: ReflectiveNettyPipeline, names: HandlerNames) {
            if (!outboundLogged) logStatus(pipeline, names, "首个出站消息前")
            if (!outboundLogged) debug?.log { "代理连接出站消息类型：${message.javaClass.name}" }
            outboundLogged = true
        }

        private fun logStatus(pipeline: ReflectiveNettyPipeline, names: HandlerNames, stage: String) {
            debug?.log {
                val installed = pipeline.contains(names.inboundRaw) || pipeline.contains(names.outboundRaw)
                val state = if (installed) "处理器仍存在" else "处理器已移除"
                "代理连接${stage}取证$state，当前 Netty 管线：${pipeline.names().joinToString(",")}"
            }
        }
    }

    /** 一条已接入 Channel 的处理器集合。 */
    private class AttachedChannel(
        private val pipeline: ReflectiveNettyPipeline,
        private val names: HandlerNames,
        private val debug: NettyForensicsDebugLogger?,
    ) {

        fun isInstalled(): Boolean = pipeline.contains(names.inboundRaw) || pipeline.contains(names.outboundRaw)

        fun logStatus(stage: String) {
            debug?.log {
                val state = if (isInstalled()) "处理器仍存在" else "处理器已移除"
                "代理连接${stage}取证$state，当前 Netty 管线：${pipeline.names().joinToString(",")}"
            }
        }

        fun remove() {
            // 由入站处理器的 handlerRemoved 在 EventLoop 内结算，避免断连线程和解码线程同时弹出队列。
            pipeline.remove(names.all())
        }
    }
}

/** 代理实现对象的公开 getter 链，最终对象必须是 Netty Channel。 */
private object ReflectiveNettyChannelLocator {

    fun find(connection: Any, getterPath: List<String>): Any? = runCatching {
        var current = connection
        getterPath.forEach { getter -> current = invokeGetter(current, getter) ?: readField(current, getter) ?: return@runCatching null }
        current.takeIf(::isChannel)
    }.getOrNull()

    // getter/字段 lookup 按类缓存:连接装配虽非高频,但同版本服务器的连接类与方法集固定,
    // 没有理由每连接重扫全方法表与层级字段(反射查找必须缓存的硬规则)。
    private fun invokeGetter(value: Any, name: String): Any? = getterOf(value.javaClass, name)
        .map { method -> runCatching { method.invoke(value) }.getOrNull() }
        .orElse(null)

    private fun getterOf(type: Class<*>, name: String): java.util.Optional<Method> =
        getterCache.computeIfAbsent(GetterKey(type, name)) { key ->
            java.util.Optional.ofNullable(
                key.type.methods.firstOrNull { method -> method.name == key.name && method.parameterTypes.isEmpty() },
            )
        }

    private fun readField(value: Any, getterName: String): Any? = fieldOf(value.javaClass, getterName)
        .map { field -> runCatching { field.get(value) }.getOrNull() }
        .orElse(null)

    private fun fieldOf(type: Class<*>, getterName: String): java.util.Optional<java.lang.reflect.Field> =
        fieldCache.computeIfAbsent(GetterKey(type, getterName)) { key ->
            java.util.Optional.ofNullable(
                generateSequence(key.type) { it.superclass }
                    .flatMap { current -> current.declaredFields.asSequence() }
                    .firstOrNull { field -> field.name in fieldNames(key.name) }
                    ?.also { field -> runCatching { field.isAccessible = true } },
            )
        }

    private data class GetterKey(val type: Class<*>, val name: String)

    private val getterCache = ConcurrentHashMap<GetterKey, java.util.Optional<Method>>()
    private val fieldCache = ConcurrentHashMap<GetterKey, java.util.Optional<java.lang.reflect.Field>>()

    private fun propertyName(getterName: String): String = getterName
        .removePrefix(GETTER_PREFIX)
        .replaceFirstChar { character -> character.lowercase() }

    private fun fieldNames(getterName: String): Set<String> = when (getterName) {
        BUNGEE_CHANNEL_GETTER, BUNGEE_HANDLE_GETTER -> setOf(BUNGEE_CHANNEL_FIELD, propertyName(getterName))
        else -> setOf(propertyName(getterName))
    }

    private fun isChannel(value: Any): Boolean = runCatching {
        val channelType = Class.forName(CHANNEL_CLASS, false, value.javaClass.classLoader)
        channelType.isAssignableFrom(value.javaClass)
    }.getOrDefault(false)

    private const val CHANNEL_CLASS = "io.netty.channel.Channel"
    private const val GETTER_PREFIX = "get"
    private const val BUNGEE_CHANNEL_GETTER = "getCh"
    private const val BUNGEE_HANDLE_GETTER = "getHandle"
    private const val BUNGEE_CHANNEL_FIELD = "ch"
}

/** 不直接依赖特定 Netty 版本的最小 ChannelPipeline 反射门面。 */
private class ReflectiveNettyPipeline private constructor(private val pipeline: Any, private val loader: ClassLoader) {

    // 获取、转服验证和断线移除共用方法表。ClassValue 不把已卸载的代理类加载器挂在静态 Map 上。
    private val access = methods.get(pipeline.javaClass)

    private class Access(type: Class<*>) {
        private val all = type.methods
        val get = lookup(GET, String::class.java)
        val remove = lookup(REMOVE, String::class.java)
        val names = lookup(NAMES)
        val before = insertion(ADD_BEFORE)
        val after = insertion(ADD_AFTER)

        private fun lookup(name: String, vararg args: Class<*>): Method? =
            all.firstOrNull { it.name == name && it.parameterTypes.contentEquals(args) }

        private fun insertion(name: String): Method? = all.firstOrNull {
            it.name == name && it.parameterCount == 3 &&
                it.parameterTypes[0] == String::class.java && it.parameterTypes[1] == String::class.java
        }
    }


    fun createHandler(inbound: (Any) -> Unit, outbound: (Any) -> Unit, onRemoved: (() -> Unit)?): Any? = runCatching {
        val inboundHandler = Class.forName(INBOUND_HANDLER_CLASS, false, loader)
        val outboundHandler = Class.forName(OUTBOUND_HANDLER_CLASS, false, loader)
        Proxy.newProxyInstance(loader, arrayOf(inboundHandler, outboundHandler), ReflectiveNettyHandler(inbound, outbound, onRemoved))
    }.getOrNull()

    fun addBefore(baseName: String, name: String, handler: Any): Boolean = add(ADD_BEFORE, baseName, name, handler)

    fun addAfter(baseName: String, name: String, handler: Any): Boolean = add(ADD_AFTER, baseName, name, handler)

    fun contains(name: String): Boolean = runCatching { access.get?.invoke(pipeline, name) != null }.getOrDefault(false)

    fun remove(names: List<String>) {
        names.filter(::contains).forEach { name -> runCatching { access.remove?.invoke(pipeline, name) } }
    }

    fun names(): List<String> = runCatching {
        val names = access.names?.invoke(pipeline) as? Collection<*>
        names?.mapNotNull { it as? String } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun add(methodName: String, baseName: String, name: String, handler: Any): Boolean = runCatching {
        if (contains(name)) return true
        val method = if (methodName == ADD_BEFORE) access.before else access.after
        if (method == null) return false
        method.invoke(pipeline, baseName, name, handler)
        contains(name)
    }.getOrDefault(false)

    companion object {
        private val methods = object : ClassValue<Access>() {
            override fun computeValue(type: Class<*>): Access = Access(type)
        }
        private val pipelineGetters = object : ClassValue<Method>() {
            override fun computeValue(type: Class<*>): Method = type.getMethod(PIPELINE)
        }

        fun create(channel: Any): ReflectiveNettyPipeline? = runCatching {
            val pipeline = pipelineGetters.get(channel.javaClass).invoke(channel)
            ReflectiveNettyPipeline(pipeline, channel.javaClass.classLoader)
        }.getOrNull()

        private const val PIPELINE = "pipeline"
        private const val GET = "get"
        private const val ADD_BEFORE = "addBefore"
        private const val ADD_AFTER = "addAfter"
        private const val REMOVE = "remove"
        private const val NAMES = "names"
        private const val INBOUND_HANDLER_CLASS = "io.netty.channel.ChannelInboundHandler"
        private const val OUTBOUND_HANDLER_CLASS = "io.netty.channel.ChannelOutboundHandler"
    }
}

/** 动态处理器只做无阻塞回调和原样转发，不保留 Netty 消息对象。 */
private class ReflectiveNettyHandler(
    private val inbound: (Any) -> Unit,
    private val outbound: (Any) -> Unit,
    private val onRemoved: (() -> Unit)?,
) : InvocationHandler {

    override fun invoke(proxy: Any, method: Method, rawArguments: Array<Any?>?): Any? {
        val arguments = rawArguments ?: emptyArray()
        if (method.declaringClass == Any::class.java) return objectMethod(proxy, method.name, arguments)
        val context = arguments.firstOrNull() ?: return null
        return when (method.name) {
            CHANNEL_READ -> forwardRead(context, arguments)
            WRITE -> forwardWrite(context, arguments)
            HANDLER_REMOVED -> onRemoved?.invoke()
            HANDLER_ADDED -> null
            else -> forward(context, method.name, arguments.drop(1).toTypedArray())
        }
    }

    private fun forwardRead(context: Any, arguments: Array<Any?>): Any? {
        arguments.getOrNull(MESSAGE_ARGUMENT)?.let { message -> runCatching { inbound(message) } }
        return invokeContext(context, FIRE_CHANNEL_READ, arguments.drop(1).toTypedArray())
    }

    private fun forwardWrite(context: Any, arguments: Array<Any?>): Any? {
        arguments.getOrNull(MESSAGE_ARGUMENT)?.let { message -> runCatching { outbound(message) } }
        return invokeContext(context, WRITE, arguments.drop(1).toTypedArray())
    }

    private fun forward(context: Any, methodName: String, arguments: Array<Any?>): Any? = when (methodName) {
        EXCEPTION_CAUGHT -> invokeContext(context, FIRE_EXCEPTION_CAUGHT, arguments)
        CHANNEL_REGISTERED, CHANNEL_UNREGISTERED, CHANNEL_ACTIVE, CHANNEL_INACTIVE,
        CHANNEL_READ_COMPLETE, USER_EVENT_TRIGGERED, CHANNEL_WRITABILITY_CHANGED ->
            invokeContext(context, "fire${methodName.capitalized()}", arguments)
        else -> invokeContext(context, methodName, arguments)
    }

    private fun invokeContext(context: Any, name: String, arguments: Array<Any?>): Any? {
        val contextType = contextInterface(context) ?: return null
        return contextType.methods
            .firstOrNull { candidate -> compatible(candidate, name, arguments) }
            ?.let { method -> invokeMethod(method, context, arguments) }
    }

    /** 从公开接口取得方法，避免反射调用 Netty 包私有 Context 实现时触发访问异常。 */
    private fun contextInterface(context: Any): Class<*>? = runCatching {
        Class.forName(CONTEXT_CLASS, false, context.javaClass.classLoader)
    }.getOrNull()

    private fun invokeMethod(method: Method, context: Any, arguments: Array<Any?>): Any? = when (arguments.size) {
        0 -> method.invoke(context)
        1 -> method.invoke(context, arguments[0])
        2 -> method.invoke(context, arguments[0], arguments[1])
        3 -> method.invoke(context, arguments[0], arguments[1], arguments[2])
        else -> null
    }

    private fun compatible(method: Method, name: String, arguments: Array<Any?>): Boolean =
        method.name == name && method.parameterTypes.size == arguments.size && method.parameterTypes.indices.all { index ->
            arguments[index] == null || method.parameterTypes[index].isAssignableFrom(arguments[index]!!.javaClass)
        }

    private fun objectMethod(proxy: Any, name: String, arguments: Array<Any?>): Any? = when (name) {
        "toString" -> "ServerProbeNettyForensicsHandler"
        "hashCode" -> System.identityHashCode(proxy)
        "equals" -> proxy === arguments.firstOrNull()
        else -> null
    }

    private fun String.capitalized(): String = replaceFirstChar { it.uppercase() }

    private companion object {
        private const val HANDLER_ADDED = "handlerAdded"
        private const val HANDLER_REMOVED = "handlerRemoved"
        private const val CHANNEL_READ = "channelRead"
        private const val WRITE = "write"
        private const val EXCEPTION_CAUGHT = "exceptionCaught"
        private const val CHANNEL_REGISTERED = "channelRegistered"
        private const val CHANNEL_UNREGISTERED = "channelUnregistered"
        private const val CHANNEL_ACTIVE = "channelActive"
        private const val CHANNEL_INACTIVE = "channelInactive"
        private const val CHANNEL_READ_COMPLETE = "channelReadComplete"
        private const val USER_EVENT_TRIGGERED = "userEventTriggered"
        private const val CHANNEL_WRITABILITY_CHANGED = "channelWritabilityChanged"
        private const val FIRE_CHANNEL_READ = "fireChannelRead"
        private const val FIRE_EXCEPTION_CAUGHT = "fireExceptionCaught"
        private const val MESSAGE_ARGUMENT = 1
        private const val CONTEXT_CLASS = "io.netty.channel.ChannelHandlerContext"
    }
}

/** 以反射分块读取 ByteBuf，避免整包复制或跨 EventLoop 持有。 */
private object ReflectiveNettyByteBufReader {

    fun read(message: Any, platformId: String, direction: PacketDirection, maxPayloadBytes: Int): NettyRawPacketCapture? {
        val access = ByteBufAccess.create(message) ?: return null
        val length = access.readableBytes().coerceAtLeast(0)
        val candidate = ByteArray(length.coerceAtMost(maxPayloadBytes.coerceAtLeast(0)))
        val digest = sha256Digest()
        val base = access.readerIndex()
        val packetId = if (length <= candidate.size) {
            // 快路径（绝大多数包）：一次读进候选缓冲、一趟哈希，零中间数组分配。
            access.getBytes(base, candidate)
            digest.update(candidate, 0, length)
            readVarInt(candidate, length)
        } else {
            val chunk = CHUNK_BUFFER.get()
            var offset = 0
            var firstId: Int? = null
            while (offset < length) {
                val size = (length - offset).coerceAtMost(chunk.size)
                access.getBytes(base + offset, chunk, 0, size)
                // 候选截断不应影响包号，且不得读到上次分块遗留的字节。
                if (offset == 0) firstId = readVarInt(chunk, size)
                digest.update(chunk, 0, size)
                val copied = (candidate.size - offset).coerceAtMost(size)
                if (copied > 0) System.arraycopy(chunk, 0, candidate, offset, copied)
                offset += size
            }
            firstId
        }
        return NettyRawPacketCapture(
            length,
            hex(digest.digest()),
            candidate,
            NettyFallbackPacketTypes.of(platformId, direction, packetId),
        )
    }

    /** 取证存储关闭期间的轻量读取：只读长度与 VarInt 头部判别的数个前缀字节。 */
    fun recordLightweight(message: Any, direction: PacketDirection, pairing: NettyPacketPairing) {
        val access = ByteBufAccess.create(message) ?: return
        val length = access.readableBytes().coerceAtLeast(0)
        if (direction == PacketDirection.EGRESS && pairing.recordDecodedOutbound(length)) return
        val prefix = PREFIX_BUFFER.get()
        val prefixLen = length.coerceAtMost(MAX_VAR_INT_BYTES)
        if (prefixLen > 0) access.getBytes(access.readerIndex(), prefix, 0, prefixLen)
        pairing.recordLightweight(direction, length, readVarInt(prefix, prefixLen))
    }

    private fun readVarInt(bytes: ByteArray, length: Int): Int? {
        var result = 0
        val limit = length.coerceAtMost(MAX_VAR_INT_BYTES)
        for (index in 0 until limit) {
            val byte = bytes[index].toInt()
            result = result or ((byte and VALUE_MASK) shl (BITS_PER_BYTE * index))
            if (byte and CONTINUATION_MASK == 0) return result
        }
        return null
    }

    /** 十六进制按位查表一次成型；逐字节 format 会在 EventLoop 上每包产生数十个临时字符串。 */
    /** 摘要定长 32 字节（64 字符），线程缓冲复用消除每包一次 char[] 分配；String 构造拷贝内容不留可变状态。 */
    private fun hex(bytes: ByteArray): String {
        val chars = HEX_BUFFER.get()
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            chars[index * 2] = HEX_DIGITS[value ushr 4]
            chars[index * 2 + 1] = HEX_DIGITS[value and 0xF]
        }
        return String(chars, 0, bytes.size * 2)
    }

    /** EventLoop 线程复用 digest 实例（reset 语义）；每包 getInstance 会重复走提供者查找与对象分配。 */
    private fun sha256Digest(): MessageDigest {
        val digest = DIGEST_CACHE.get()
        digest.reset()
        return digest
    }

    private val DIGEST_CACHE: ThreadLocal<MessageDigest> = ThreadLocal.withInitial { MessageDigest.getInstance(SHA_256) }
    private val HEX_BUFFER: ThreadLocal<CharArray> = ThreadLocal.withInitial { CharArray(SHA256_HEX_CHARS) }
    private val PREFIX_BUFFER: ThreadLocal<ByteArray> = ThreadLocal.withInitial { ByteArray(MAX_VAR_INT_BYTES) }
    private const val SHA256_HEX_CHARS = 64
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    private class ByteBufAccess private constructor(
        private val value: Any,
        private val methods: Methods,
    ) {

        fun readableBytes(): Int = methods.readableBytes.invoke(value) as Int

        fun readerIndex(): Int = methods.readerIndex.invoke(value) as Int

        fun getBytes(index: Int, bytes: ByteArray) {
            methods.getBytes.invoke(value, index, bytes)
        }

        fun getBytes(index: Int, bytes: ByteArray, offset: Int, length: Int) {
            methods.getBytesRange.invoke(value, index, bytes, offset, length)
        }

        private class Methods(
            val readableBytes: Method,
            val readerIndex: Method,
            val getBytes: Method,
            val getBytesRange: Method,
        )

        companion object {
            /** 方法查找结果按类缓存（含否定结果）：每包全方法表拷贝是 EventLoop 实测第一热点。 */
            private val methodCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.util.Optional<Methods>>()

            fun create(value: Any): ByteBufAccess? {
                val type = value.javaClass
                val methods = methodCache.computeIfAbsent(type) {
                    java.util.Optional.ofNullable(lookupMethods(type))
                }.orElse(null) ?: return null
                return ByteBufAccess(value, methods)
            }

            private fun lookupMethods(type: Class<*>): Methods? {
                if (!isByteBuf(type)) return null
                val readable = type.methods.firstOrNull { it.name == "readableBytes" && it.parameterTypes.isEmpty() } ?: return null
                val index = type.methods.firstOrNull { it.name == "readerIndex" && it.parameterTypes.isEmpty() } ?: return null
                val bytes = type.methods.firstOrNull { method ->
                    method.name == "getBytes" && method.parameterTypes.contentEquals(
                        arrayOf(Int::class.javaPrimitiveType, ByteArray::class.java),
                    )
                } ?: return null
                val bytesRange = type.methods.firstOrNull { method ->
                    method.name == "getBytes" && method.parameterTypes.contentEquals(
                        arrayOf(
                            Int::class.javaPrimitiveType,
                            ByteArray::class.java,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType,
                        ),
                    )
                } ?: return null
                return Methods(readable, index, bytes, bytesRange)
            }

            private fun isByteBuf(type: Class<*>?): Boolean {
                if (type == null) return false
                if (type.name == BYTE_BUF_CLASS) return true
                return isByteBuf(type.superclass) || type.interfaces.any(::isByteBuf)
            }
        }
    }

    private const val SHA_256 = "SHA-256"
    private const val CHUNK_BYTES = 8 * 1_024
    private val CHUNK_BUFFER = ThreadLocal.withInitial { ByteArray(CHUNK_BYTES) }
    private const val MAX_VAR_INT_BYTES = 5
    private const val BITS_PER_BYTE = 7
    private const val VALUE_MASK = 0x7F
    private const val CONTINUATION_MASK = 0x80
    private const val BYTE_BUF_CLASS = "io.netty.buffer.ByteBuf"
}

/** 不在平台级静态映射中保留已经卸载的包类。 */
private val SIMPLE_NAMES = object : ClassValue<String>() {
    override fun computeValue(type: Class<*>): String = type.simpleName.ifEmpty { type.name.substringAfterLast('.') }
}

internal fun simpleNameOfType(type: Class<*>): String = SIMPLE_NAMES.get(type)

/** 类名是否疑似插件消息包；只依赖类名，可安全用于按类缓存分流。 */
internal fun isPluginMessageName(simpleName: String): Boolean =
    simpleName.contains("PluginMessage", ignoreCase = true) || simpleName.contains("CustomPayload", ignoreCase = true)

/** 以跨版本反射提取代理 Plugin Message 频道；无法提取时不可命中白名单。 */
internal object ReflectivePluginMessageChannel {

    fun resolve(packet: Any): String? {
        if (!isPluginMessage(simpleNameOfType(packet.javaClass))) return null
        val channel = invokeNamed(packet, CHANNEL_METHOD_NAMES) ?: stringField(packet) ?: nestedPayloadChannel(packet)
        return channel ?: UNRESOLVED_CHANNEL
    }

    private fun nestedPayloadChannel(packet: Any): String? = invokeNamed(packet, PAYLOAD_METHOD_NAMES)
        ?.let { payload -> invokeNamed(payload, IDENTIFIER_METHOD_NAMES) }

    // 反射查找按类缓存:代理 Plugin Message 是每包必经路径,全层级/全方法表重扫属热路径浪费;
    // 包类在进程内不可变,lookup 结果同样不变,逐包变化的只是字段/方法返回的值本身。
    private fun stringField(packet: Any): String? = stringFieldOf(packet.javaClass)
        .map { field -> runCatching { field.get(packet) as? String }.getOrNull() }
        .orElse(null)
        ?.takeIf(String::isNotBlank)

    private fun stringFieldOf(type: Class<*>): java.util.Optional<java.lang.reflect.Field> =
        stringFieldCache.computeIfAbsent(type) { key ->
            java.util.Optional.ofNullable(
                generateSequence(key) { it.superclass }
                    .flatMap { current -> current.declaredFields.asSequence() }
                    .firstOrNull { field -> field.type == String::class.java }
                    ?.also { field -> runCatching { field.isAccessible = true } },
            )
        }

    private fun invokeNamed(target: Any, names: Set<String>): String? = methodOf(target.javaClass, names)
        .map { method -> runCatching { method.invoke(target)?.toString() }.getOrNull() }
        .orElse(null)
        ?.takeIf(String::isNotBlank)

    private fun methodOf(type: Class<*>, names: Set<String>): java.util.Optional<Method> =
        methodCache.computeIfAbsent(MethodKey(type, names)) { key ->
            java.util.Optional.ofNullable(
                key.type.methods.firstOrNull { method -> method.name in key.names && method.parameterTypes.isEmpty() },
            )
        }

    private data class MethodKey(val type: Class<*>, val names: Set<String>)

    private val methodCache = ConcurrentHashMap<MethodKey, java.util.Optional<Method>>()
    private val stringFieldCache = ConcurrentHashMap<Class<*>, java.util.Optional<java.lang.reflect.Field>>()

    private fun isPluginMessage(simpleName: String): Boolean = isPluginMessageName(simpleName)

    private const val UNRESOLVED_CHANNEL = "<未解析插件频道>"
    private val CHANNEL_METHOD_NAMES = setOf("getChannel", "channel", "getTag", "tag", "getIdentifier", "identifier")
    private val PAYLOAD_METHOD_NAMES = setOf("getPayload", "payload")
    private val IDENTIFIER_METHOD_NAMES = CHANNEL_METHOD_NAMES + setOf("getId", "id")
}

/** 从代理公开玩家对象的稳定 getter 提取连接身份，避免平台 API 进入服务签名。 */
object ReflectiveNettyPacketIdentity {

    /** 读取 UUID、名字与远端 IP；缺失信息保留为空，不影响流量聚合。 */
    fun resolve(player: Any, nameGetter: String, addressGetter: String): NettyPacketIdentity = NettyPacketIdentity(
        playerUuid = invoke(player, UUID_GETTER)?.toString(),
        playerName = invoke(player, nameGetter)?.toString(),
        ip = (invoke(player, addressGetter) as? java.net.InetSocketAddress)?.address?.hostAddress,
    )

    // 反射查找按（类, 方法名）缓存：公开玩家的身份解析在代理抓包路径上每包必经，
    // `Class#getMethods` 每次全表拷贝属热路径浪费；类在进程内不可变，查找结果可安全缓存。
    private fun invoke(target: Any, name: String): Any? = identityMethodCache
        .computeIfAbsent(MethodKey(target.javaClass, name)) { key ->
            java.util.Optional.ofNullable(
                key.type.methods.firstOrNull { method -> method.name == key.name && method.parameterTypes.isEmpty() },
            )
        }
        .map { method -> runCatching { method.invoke(target) }.getOrNull() }
        .orElse(null)

    private data class MethodKey(val type: Class<*>, val name: String)

    private val identityMethodCache = ConcurrentHashMap<MethodKey, java.util.Optional<java.lang.reflect.Method>>()

    private const val UUID_GETTER = "getUniqueId"
}
