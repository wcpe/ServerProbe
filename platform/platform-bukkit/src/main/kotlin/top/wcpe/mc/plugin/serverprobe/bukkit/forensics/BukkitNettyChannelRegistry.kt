package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import org.bukkit.entity.Player
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 接入 Bukkit 玩家 Netty Channel 的双向取证：定位与插桩仍走反射，事件转发已改为静态派发。 */
internal class BukkitNettyChannelRegistry(
    private val recorder: BukkitPacketForensicsRecorder,
    private val maxPayloadBytes: Int,
    private val payloadCaptureActive: () -> Boolean = { true },
) {

    private val attached = ConcurrentHashMap<Any, AttachedChannel>()
    private val sequence = AtomicLong()

    /** 将三个处理器接入登录后已可用的玩家连接；同一 Channel 重复调用不重复插入。 */
    fun attach(player: Player): Boolean {
        val channel = BukkitPlayerChannelLocator.find(player) ?: run {
            ProbeLogger.warn("无法定位玩家 ${player.name} 的 Netty Channel，已跳过本次数据包取证")
            return false
        }
        attached[channel]?.takeIf { it.isInstalled() }?.let { return true }
        attached.remove(channel)?.remove()
        return createAttachment(channel, player)?.let { attachment ->
            attached.putIfAbsent(channel, attachment)?.let { attachment.remove(); true } ?: true
        } ?: run {
            ProbeLogger.warn("无法向玩家 ${player.name} 的 Netty Pipeline 插入取证处理器，已跳过本次数据包取证")
            false
        }
    }

    /** 移除一个玩家连接的所有处理器；连接已关闭或已移除时同样安全。 */
    fun detach(player: Player) {
        BukkitPlayerChannelLocator.find(player)?.let { channel -> attached.remove(channel)?.remove() }
    }

    /** 插件卸载时释放所有可能仍存在的连接处理器。 */
    fun detachAll() {
        attached.entries.toList().forEach { (channel, attachment) ->
            if (attached.remove(channel, attachment)) attachment.remove()
        }
    }

    private fun createAttachment(channel: Any, player: Player): AttachedChannel? {
        val pipeline = ChannelPipelineAccess.create(channel) ?: run {
            ProbeLogger.warn("无法访问玩家 ${player.name} 的 Netty Pipeline")
            return null
        }
        val pairing = BukkitPacketPairing(identityOf(player), recorder, payloadCaptureActive)
        val id = sequence.incrementAndGet()
        val names = HandlerNames(id)
        val decoded = pipeline.createHandler(
            inbound = pairing::onInboundPacket,
            outbound = pairing::onOutboundPacket,
            onRemoved = null,
        ) ?: return handlerCreationFailed(player, "已解码")
        val inboundRaw = pipeline.createHandler(
            inbound = { message -> capture(message, PacketDirection.INGRESS)?.let(pairing::onInboundRaw) },
            outbound = {},
            onRemoved = pairing::flush,
        ) ?: return handlerCreationFailed(player, "入站原始")
        val outboundRaw = pipeline.createHandler(
            inbound = {},
            outbound = { message -> capture(message, PacketDirection.EGRESS)?.let(pairing::onOutboundRaw) },
            onRemoved = null,
        ) ?: return handlerCreationFailed(player, "出站原始")
        val decodedAdded = pipeline.addBefore(PACKET_HANDLER, names.decoded, decoded)
        pairing.decodedHandlerAvailable = decodedAdded
        val inboundAdded = pipeline.addBefore(DECODER_HANDLER, names.inboundRaw, inboundRaw)
        val outboundAdded = pipeline.addBefore(ENCODER_HANDLER, names.outboundRaw, outboundRaw)
        if (!inboundAdded && !outboundAdded) {
            ProbeLogger.warn("玩家 ${player.name} 的 Netty Pipeline 未找到 decoder/encoder，现有处理器=${pipeline.names()}")
        }
        return attachment(pipeline, names, pairing, inboundAdded || outboundAdded)
    }

    private fun handlerCreationFailed(player: Player, type: String): AttachedChannel? {
        ProbeLogger.warn("无法为玩家 ${player.name} 创建${type} Netty 取证处理器")
        return null
    }

    private fun attachment(
        pipeline: ChannelPipelineAccess,
        names: HandlerNames,
        pairing: BukkitPacketPairing,
        active: Boolean,
    ): AttachedChannel? {
        if (!active) {
            pipeline.remove(names.all())
            return null
        }
        return AttachedChannel(pipeline, names, pairing)
    }

    private fun capture(message: Any, direction: PacketDirection): RawPacketCapture? =
        runCatching {
            // 取证存储关闭时明细不会入队，逐包 SHA-256/hex/载荷拷贝全是丢弃的计算；
            // 降级为长度+回退类型判别所需的轻量读取，流量聚合语义不变。
            if (payloadCaptureActive()) {
                BukkitNettyByteBufReader.read(message, direction, maxPayloadBytes)
            } else {
                BukkitNettyByteBufReader.readLightweight(message, direction)
            }
        }.getOrNull()

    private fun identityOf(player: Player): BukkitPacketIdentity = BukkitPacketIdentity(
        playerUuid = player.uniqueId.toString(),
        playerName = player.name,
        ip = player.address?.address?.hostAddress,
    )

    /** 当前 Channel 的处理器名称与拆除操作。 */
    private class AttachedChannel(
        private val pipeline: ChannelPipelineAccess,
        private val names: HandlerNames,
        private val pairing: BukkitPacketPairing,
    ) {

        fun isInstalled(): Boolean = pipeline.contains(names.inboundRaw) || pipeline.contains(names.outboundRaw)

        fun remove() {
            pairing.flush()
            pipeline.remove(names.all())
        }
    }

    /** 每连接唯一的处理器名称，避免与旧实例及其他插件冲突。 */
    private data class HandlerNames(private val id: Long) {
        val decoded = "serverprobe-forensics-decoded-$id"
        val inboundRaw = "serverprobe-forensics-inbound-$id"
        val outboundRaw = "serverprobe-forensics-outbound-$id"

        fun all(): List<String> = listOf(decoded, inboundRaw, outboundRaw)
    }

    private companion object {
        private const val DECODER_HANDLER = "decoder"
        private const val ENCODER_HANDLER = "encoder"
        private const val PACKET_HANDLER = "packet_handler"
    }
}

/** 从 Bukkit 玩家实现的 NMS 连接对象图中有界寻找 Netty Channel。 */
internal object BukkitPlayerChannelLocator {

    fun find(player: Player): Any? = runCatching {
        val handle = player.javaClass.methods.firstOrNull { it.name == GET_HANDLE && it.parameterTypes.isEmpty() }
            ?.invoke(player) ?: return null
        findFromHandle(handle)
    }.getOrNull()

    /** 供回归测试直接验证连接对象图；生产入口仍只从 Bukkit Player 开始。 */
    internal fun findFromHandle(handle: Any): Any? = runCatching { breadthFirst(handle) }.getOrNull()

    private fun breadthFirst(root: Any): Any? {
        val queue = ArrayDeque<Node>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        queue.add(Node(root, 0))
        while (queue.isNotEmpty() && visited.size < MAX_VISITED_NODES) {
            val node = queue.removeFirst()
            if (!visited.add(node.value)) continue
            if (isChannel(node.value)) return node.value
            if (node.depth < MAX_GRAPH_DEPTH) fields(node.value).forEach { queue.add(Node(it, node.depth + 1)) }
        }
        return null
    }

    private fun fields(value: Any): Sequence<Any> = sequence {
        var type: Class<*>? = value.javaClass
        while (type != null && type.name !in STOP_TYPES) {
            type.declaredFields.filterNot { field -> Modifier.isStatic(field.modifiers) || field.type.isPrimitive }
                .forEach { field ->
                    val child = runCatching { field.isAccessible = true; field.get(value) }.getOrNull()
                    if (child != null) yield(child)
                }
            type = type.superclass
        }
    }

    private fun isChannel(value: Any): Boolean = runCatching {
        val channel = Class.forName(CHANNEL_CLASS, false, value.javaClass.classLoader)
        channel.isAssignableFrom(value.javaClass)
    }.getOrDefault(false)

    private data class Node(val value: Any, val depth: Int)

    private const val GET_HANDLE = "getHandle"
    private const val CHANNEL_CLASS = "io.netty.channel.Channel"
    // Spigot 1.20.1 的 ServerPlayer 对象图包含大量世界状态字段，连接不保证落在前 64 个引用内。
    private const val MAX_GRAPH_DEPTH = 8
    private const val MAX_VISITED_NODES = 1_024
    private val STOP_TYPES = setOf("java.lang.Object", "java.lang.Class")
}

/**
 * 对 Netty ChannelPipeline 的最小反射门面，避免平台模块编译依赖 Netty 版本。
 *
 * 只保留 pipeline 上的反射操作（`addBefore` / `get` / `names` / `remove`）——
 * 处理器实例本身直接 new，不再需要类加载器。
 */
internal class ChannelPipelineAccess private constructor(private val pipeline: Any) {

    /**
     * 构造取证处理器实例。
     *
     * 直接 new 一个 ChannelDuplexHandler 子类，不再走 Proxy.newProxyInstance：
     * 后者要求运行期用反射拿到接口类，且每次事件都要反射转发（见 NetworkForensicsHandler 注释）。
     */
    fun createHandler(inbound: (Any) -> Unit, outbound: (Any) -> Unit, onRemoved: (() -> Unit)?): Any? =
        runCatching { NetworkForensicsHandler(inbound, outbound, onRemoved) as Any }.getOrNull()

    fun addBefore(baseName: String, name: String, handler: Any): Boolean = runCatching {
        if (contains(name)) return true
        method(ADD_BEFORE, 3).invoke(pipeline, baseName, name, handler)
        contains(name)
    }.getOrDefault(false)

    fun contains(name: String): Boolean = runCatching { stringMethod(GET).invoke(pipeline, name) != null }.getOrDefault(false)

    fun names(): List<String> = runCatching {
        @Suppress("UNCHECKED_CAST")
        method(NAMES, 0).invoke(pipeline) as? List<String> ?: emptyList()
    }.getOrDefault(emptyList())

    fun remove(names: List<String>) {
        names.filter(::contains).forEach { name -> runCatching { stringMethod(REMOVE).invoke(pipeline, name) } }
    }

    private fun method(name: String, parameterCount: Int): Method = pipeline.javaClass.methods
        .first { candidate -> candidate.name == name && candidate.parameterTypes.size == parameterCount }
        .apply { isAccessible = true }

    private fun stringMethod(name: String): Method = pipeline.javaClass.methods
        .first { candidate -> candidate.name == name && candidate.parameterTypes.contentEquals(arrayOf(String::class.java)) }
        .apply { isAccessible = true }

    companion object {
        fun create(channel: Any): ChannelPipelineAccess? = runCatching {
            val method = channel.javaClass.methods
                .first { it.name == PIPELINE && it.parameterTypes.isEmpty() }
                .apply { isAccessible = true }
            val pipeline = method.invoke(channel)
            ChannelPipelineAccess(pipeline)
        }.getOrNull()

        private const val PIPELINE = "pipeline"
        private const val GET = "get"
        private const val ADD_BEFORE = "addBefore"
        private const val REMOVE = "remove"
        private const val NAMES = "names"
    }
}

/**
 * 取证处理器：直接继承 Netty 的 ChannelDuplexHandler，全程静态派发。
 *
 * 为什么不再用动态 Proxy + 反射转发：出站写是每个数据包的必经路径，此前每包都要
 * 反射查找方法、逐参比较类型并 setAccessible，采样中反射转发本身即占 inclusive 71%；
 * 而改用「缓存 Method 再反射调用」虽然降低了查找成本，却把参数传递从「裁剪后的数组」
 * 改成了「原数组 + 偏移量」，一旦索引语义出现偏差就会静默吞包（实测表现为客户端回给
 * 服务端的 keep_alive 送不到，30 秒后整条连接被判 Timed out）。
 *
 * 这里改为编译期绑定：`super.channelRead(...)` / `ctx.write(...)` 由 JIT 直接内联，
 * 既没有反射开销，也没有「找不到方法就返回 null 把包丢掉」的可能性。
 * 所依赖的 ChannelDuplexHandler/ChannelHandlerContext 签名自 Netty 4.0 起未变，
 * 因此编译期绑定不影响跨版本运行。
 */
internal class NetworkForensicsHandler(
    private val inbound: (Any) -> Unit,
    private val outbound: (Any) -> Unit,
    private val onRemoved: (() -> Unit)?,
) : ChannelDuplexHandler() {

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        runCatching { inbound(msg) }
        super.channelRead(ctx, msg)
    }

    override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
        runCatching { outbound(msg) }
        super.write(ctx, msg, promise)
    }

    override fun handlerRemoved(ctx: ChannelHandlerContext) {
        runCatching { onRemoved?.invoke() }
        super.handlerRemoved(ctx)
    }
}
