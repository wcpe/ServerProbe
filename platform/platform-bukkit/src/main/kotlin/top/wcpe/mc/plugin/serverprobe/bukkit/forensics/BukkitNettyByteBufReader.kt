package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import io.netty.buffer.ByteBuf
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.core.forensics.DirectNettyByteBufReader

/** 只在平台层直连服务端的缓冲区；分块复用、完整摘要及包号缓存与代理共用同一实现。 */
internal object BukkitNettyByteBufReader : DirectNettyByteBufReader() {

    fun readLightweight(message: Any, direction: PacketDirection): RawPacketCapture? =
        readLightweight(message, PLATFORM_ID, direction)

    fun read(message: Any, direction: PacketDirection, maxPayloadBytes: Int): RawPacketCapture? =
        read(message, PLATFORM_ID, direction, maxPayloadBytes)

    override fun byteBufOf(message: Any): Any? = message as? ByteBuf

    override fun readableBytesOf(buffer: Any): Int = (buffer as ByteBuf).readableBytes()

    override fun readerIndexOf(buffer: Any): Int = (buffer as ByteBuf).readerIndex()

    override fun firstByteOf(buffer: Any, index: Int): Int = (buffer as ByteBuf).getUnsignedByte(index).toInt()

    override fun getBytesOf(buffer: Any, index: Int, dst: ByteArray, dstIndex: Int, length: Int) {
        (buffer as ByteBuf).getBytes(index, dst, dstIndex, length)
    }

    private const val PLATFORM_ID = "bukkit"
}
