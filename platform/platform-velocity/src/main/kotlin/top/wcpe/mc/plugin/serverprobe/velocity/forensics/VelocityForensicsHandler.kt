package top.wcpe.mc.plugin.serverprobe.velocity.forensics

import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyForensicsHandlerFactory

/**
 * Velocity 端的取证处理器：直接继承 Netty 的 `ChannelDuplexHandler`，**静态派发**。
 *
 * ## 为什么不用 Proxy + 反射
 *
 * 代理端承载**全部玩家流量**，取证开启后每个包都要走一次反射转发：
 * `arguments.drop(1).toTypedArray()` 复制数组、`Class.forName` 查接口、
 * `methods` 全表遍历、逐参比较类型——都是每包的固定开销，随在线人数线性放大。
 *
 * 改为编译期绑定后，`super.channelRead` / `super.write` 由 JIT 直接内联，
 * 既没有反射开销，也没有「找不到方法就返回 null 把包丢掉」的可能性。
 *
 * 所依赖的签名自 Netty 4.0 起未变，Velocity 各版本均可运行。
 */
internal class VelocityForensicsHandler(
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

/** 供 [top.wcpe.mc.plugin.serverprobe.core.forensics.ReflectiveNettyForensicsRegistry] 注入的工厂。 */
internal object VelocityForensicsHandlerFactory : NettyForensicsHandlerFactory {

    override fun create(inbound: (Any) -> Unit, outbound: (Any) -> Unit, onRemoved: (() -> Unit)?): Any =
        VelocityForensicsHandler(inbound, outbound, onRemoved)
}
