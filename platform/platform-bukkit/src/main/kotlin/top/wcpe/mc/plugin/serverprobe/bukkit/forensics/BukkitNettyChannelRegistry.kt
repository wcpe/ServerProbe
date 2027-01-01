package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.channel.Channel
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelPipeline
import io.netty.channel.ChannelPromise
import org.bukkit.entity.Player
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 接入 Bukkit 玩家 Netty Channel 的双向取证：仅定位 NMS 连接使用反射。 */
internal class BukkitNettyChannelRegistry(
    private val recorder: BukkitPacketForensicsRecorder,
    private val payloadCaptureActive: () -> Boolean = { true },
) {

    private val attached = ConcurrentHashMap<Channel, Registration>()
    @Volatile
    private var closed = false
    private val sequence = AtomicLong()

    /** 后台预加载常见连接路径和处理器。这里不读取任何玩家，也不把处理器挂到连接上。 */
    fun warmUp(serverClass: Class<*>) {
        runCatching {
            val playerType = Class.forName(serverClass.`package`.name + ".entity.CraftPlayer", false, serverClass.classLoader)
            BukkitPlayerChannelLocator.prepare(playerType)
        }
        runCatching { Handlers(BukkitPacketIdentity(null, null, null)) }
    }

    /** 只在玩家所属线程解析连接并复制身份。返回值表示请求已受理，不等待网络线程。 */
    fun attach(player: Player): Boolean {
        val channel = BukkitPlayerChannelLocator.find(player) ?: return false
        val identity = runCatching { identityOf(player) }.getOrNull() ?: return false
        return attach(channel, identity)
    }

    internal fun attach(channel: Channel, identity: BukkitPacketIdentity): Boolean {
        if (closed || !channel.isOpen) return false
        val registration = attached.getOrPut(channel) { Registration() }
        if (closed) {
            detach(channel)
            return false
        }
        return runCatching {
            channel.eventLoop().execute { registration.install(channel, identity) }
            true
        }.getOrElse {
            attached.remove(channel, registration)
            false
        }
    }

    fun detach(player: Player) {
        BukkitPlayerChannelLocator.find(player)?.let { detach(it) }
    }

    /** 先撤销安装资格。已关闭的连接由 Netty 销毁管线，不在游戏线程尝试抢锁。 */
    internal fun detach(channel: Channel) {
        val registration = attached.remove(channel) ?: return
        runCatching { channel.eventLoop().execute { registration.remove(channel) } }
            .onFailure { ProbeLogger.warn("网络线程已停止，连接关闭时由 Netty 回收取证处理器") }
    }

    fun detachAll() {
        closed = true
        attached.keys.forEach { detach(it) }
    }

    /** 管线与配对状态仅由该连接的 EventLoop 读写。过期任务不能覆盖同一连接的新注册。 */
    private inner class Registration : ChannelFutureListener {
        private var installed: AttachedChannel? = null

        fun install(channel: Channel, identity: BukkitPacketIdentity) {
            if (closed || attached[channel] !== this) return
            if (!channel.isOpen) {
                attached.remove(channel, this)
                return
            }
            if (installed?.isInstalled() == true) return
            remove(channel)
            installed = createAttachment(channel, identity)
            if (installed == null) {
                attached.remove(channel, this)
                ProbeLogger.warn("无法安装网络取证处理器，已跳过该连接")
                return
            }
            channel.closeFuture().addListener(this)
            if (closed || attached[channel] !== this) remove(channel)
        }

        fun remove(channel: Channel) {
            val current = installed ?: return
            installed = null
            channel.closeFuture().removeListener(this)
            current.remove()
        }

        override fun operationComplete(future: ChannelFuture) {
            attached.remove(future.channel(), this)
        }
    }

    private fun createAttachment(channel: Channel, identity: BukkitPacketIdentity): AttachedChannel? {
        val pipeline = ChannelPipelineAccess.create(channel) ?: return null
        val handlers = Handlers(identity)
        val names = HandlerNames(sequence.incrementAndGet())
        val decodedAdded = pipeline.addBefore(PACKET_HANDLER, names.decoded, handlers.decoded)
        handlers.pairing.decodedHandlerAvailable = decodedAdded
        val inboundAdded = pipeline.addBefore(DECODER_HANDLER, names.inboundRaw, handlers.inboundRaw)
        val outboundAdded = pipeline.addBefore(ENCODER_HANDLER, names.outboundRaw, handlers.outboundRaw)
        if (!inboundAdded && !outboundAdded) {
            pipeline.remove(names.all())
            return null
        }
        return AttachedChannel(pipeline, names)
    }

    private inner class Handlers(identity: BukkitPacketIdentity) {
        val pairing = BukkitPacketPairing(identity, recorder, payloadCaptureActive)
        val decoded = NetworkForensicsHandler(pairing::onInboundPacket, pairing::onOutboundPacket, null)
        val inboundRaw = NetworkForensicsHandler(
            inbound = { message -> capture(message, PacketDirection.INGRESS, pairing) },
            outbound = {},
            onRemoved = pairing::flush,
        )
        val outboundRaw = NetworkForensicsHandler(
            inbound = {},
            outbound = { message -> capture(message, PacketDirection.EGRESS, pairing) },
            onRemoved = null,
        )
    }

    private fun capture(message: Any, direction: PacketDirection, pairing: BukkitPacketPairing) {
        val raw = runCatching {
            if (!payloadCaptureActive()) return BukkitNettyByteBufReader.recordLightweight(message, direction, pairing)
            BukkitNettyByteBufReader.read(message, direction, recorder.maxPayloadBytes)
        }.getOrNull() ?: return
        if (direction == PacketDirection.INGRESS) pairing.onInboundRaw(raw) else pairing.onOutboundRaw(raw)
    }

    private fun identityOf(player: Player): BukkitPacketIdentity = BukkitPacketIdentity(
        playerUuid = player.uniqueId.toString(),
        playerName = player.name,
        ip = player.address?.address?.hostAddress,
    )

    /** 当前 Channel 的处理器名称与拆除操作。 */
    private class AttachedChannel(
        private val pipeline: ChannelPipelineAccess,
        private val names: HandlerNames,
    ) {

        fun isInstalled(): Boolean = pipeline.contains(names.inboundRaw) || pipeline.contains(names.outboundRaw)

        fun remove() {
            // 配对队列归 Netty 所有。由 handlerRemoved 在事件循环中清理。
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

/** 按实现类缓存访问路径。只保存方法和字段，每次从当前玩家的 handle 重新读取连接。 */
internal object BukkitPlayerChannelLocator {

    private val getHandle = object : ClassValue<Method>() {
        override fun computeValue(type: Class<*>): Method = type.getMethod("getHandle")
    }
    private class Paths(type: Class<*>) {
        val standard = runCatching { connectionPath(type) }.getOrNull()

        @Volatile
        var discovered: List<Field>? = null
    }
    private val paths = object : ClassValue<Paths>() {
        override fun computeValue(type: Class<*>) = Paths(type)
    }

    fun prepare(type: Class<*>) {
        paths.get(getHandle.get(type).returnType)
    }

    fun find(player: Player): Channel? = runCatching {
        val handle = getHandle.get(player.javaClass).invoke(player) ?: return null
        findFromHandle(handle)
    }.getOrNull()

    internal fun findFromHandle(handle: Any): Channel? = runCatching {
        val cached = paths.get(handle.javaClass)
        // 标准路径已确认但玩家连接已清空时，避免在世界对象图里误取其他玩家的 Channel。
        cached.standard?.let { return readPath(handle, it) }
        cached.discovered?.let { readPath(handle, it) } ?: breadthFirst(handle, cached)
    }.getOrNull()

    /** Spigot 和 Mojang 映射的常见三段链。兼容带版本的包名，以及声明在父类的连接字段。 */
    private fun connectionPath(type: Class<*>): List<Field>? {
        val listener = fields(type).firstOrNull { it.type.simpleName in LISTENER_TYPES } ?: return null
        val connection = fields(listener.type).firstOrNull { it.type.simpleName in CONNECTION_TYPES } ?: return null
        val channel = fields(connection.type).firstOrNull { Channel::class.java.isAssignableFrom(it.type) } ?: return null
        return listOf(listener, connection, channel).onEach { it.isAccessible = true }
    }

    private fun readPath(root: Any, path: List<Field>): Channel? {
        var value = root
        for (field in path) {
            if (!field.declaringClass.isInstance(value)) return null
            value = field.get(value) ?: return null
        }
        return value as? Channel
    }

    /** 未知布局或不同实例的中间类型改变时，重新发现路径。队列和访问表都受节点上限约束。 */
    private fun breadthFirst(root: Any, cached: Paths): Channel? {
        val queue = ArrayDeque<Node>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        visited.add(root)
        queue.add(Node(root))
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.value is Channel) {
                cached.discovered = generateSequence(node) { it.parent }.mapNotNull { it.field }.toList().asReversed()
                return node.value
            }
            if (node.depth >= MAX_GRAPH_DEPTH || visited.size >= MAX_VISITED_NODES) continue
            for (field in fields(node.value.javaClass)) {
                val child = runCatching { field.isAccessible = true; field.get(node.value) }.getOrNull()
                if (child != null && visited.add(child)) queue.add(Node(child, node, field))
                if (visited.size >= MAX_VISITED_NODES) break
            }
        }
        return null
    }

    private fun fields(start: Class<*>): Sequence<Field> = sequence {
        var type: Class<*>? = start
        while (type != null && type.name !in STOP_TYPES) {
            for (field in type.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) && !field.type.isPrimitive) yield(field)
            }
            type = type.superclass
        }
    }

    private class Node(val value: Any, val parent: Node? = null, val field: Field? = null) {
        val depth: Int = if (parent == null) 0 else parent.depth + 1
    }

    private val LISTENER_TYPES = setOf("PlayerConnection", "ServerGamePacketListenerImpl")
    private val CONNECTION_TYPES = setOf("NetworkManager", "Connection")
    // Spigot 1.20.1 的 ServerPlayer 对象图包含大量世界状态字段，连接不保证落在前 64 个引用内。
    private const val MAX_GRAPH_DEPTH = 8
    private const val MAX_VISITED_NODES = 1_024
    private val STOP_TYPES = setOf("java.lang.Object", "java.lang.Class")
}

/** Netty 管线 API 由服务端提供。直接按名称操作，避免在进退服时反复遍历方法列表。 */
internal class ChannelPipelineAccess private constructor(private val pipeline: ChannelPipeline) {
    fun addBefore(baseName: String, name: String, handler: ChannelHandler): Boolean = runCatching {
        if (!contains(name)) pipeline.addBefore(baseName, name, handler)
        contains(name)
    }.getOrDefault(false)

    fun contains(name: String): Boolean = pipeline.get(name) != null

    fun names(): List<String> = pipeline.names()

    fun remove(names: List<String>) {
        names.filter(::contains).forEach { name -> runCatching { pipeline.remove(name) } }
    }

    companion object {
        fun create(channel: Channel): ChannelPipelineAccess? = runCatching { ChannelPipelineAccess(channel.pipeline()) }.getOrNull()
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
