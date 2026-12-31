package top.wcpe.mc.plugin.serverprobe.velocity.forensics

import io.netty.buffer.ByteBuf
import top.wcpe.mc.plugin.serverprobe.core.forensics.DirectNettyByteBufReader

/**
 * Velocity 端的字节读取器：**直连 Netty `ByteBuf`**，零反射。
 *
 * 取证是每个数据包都要走的路径，而代理端承载全部玩家流量——同样的固定开销在这里
 * 被在线人数线性放大。本模块已 `compileOnly` Netty，可直接静态派发；摘要 / 分块 /
 * VarInt / hex 等公共逻辑在 core 的 [DirectNettyByteBufReader] 模板里共享。
 */
internal object VelocityByteBufReader : DirectNettyByteBufReader() {

    override fun byteBufOf(message: Any): Any? = message as? ByteBuf

    override fun readableBytesOf(buffer: Any): Int = (buffer as ByteBuf).readableBytes()

    override fun readerIndexOf(buffer: Any): Int = (buffer as ByteBuf).readerIndex()

    override fun firstByteOf(buffer: Any, index: Int): Int = (buffer as ByteBuf).getUnsignedByte(index).toInt()

    override fun getBytesOf(buffer: Any, index: Int, dst: ByteArray, dstIndex: Int, length: Int) {
        (buffer as ByteBuf).getBytes(index, dst, dstIndex, length)
    }
}
