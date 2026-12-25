package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection

/**
 * 从 Netty `ByteBuf` 读取原始字节并生成取证摘要的**平台无关接口**。
 *
 * ## 为什么需要这一层
 *
 * 取证是**每个数据包**都要走的路径。原实现（`ReflectiveNettyByteBufReader`）用反射调用
 * `readableBytes` / `readerIndex` / `getBytes`——即便缓存了方法句柄，每包仍有三次
 * `Method.invoke` 的开销。
 *
 * 但 `project:core` 是平台无关模块（Java 8，同时服务 Bukkit / BungeeCord / Velocity），
 * 不能 `compileOnly` Netty。故把「读字节」抽象成本接口：各平台模块直接
 * `(buf as ByteBuf).readableBytes()` 静态派发，零反射——公共的摘要 / 分块 / VarInt
 * 逻辑由 [DirectNettyByteBufReader] 模板承载。
 *
 * ## 未提供实现时
 *
 * [ReflectiveNettyForensicsRegistry] 会退回 `ReflectiveNettyByteBufReader`——即优化后的
 * 反射路径。两条路径产出的 [NettyRawPacketCapture] 语义完全一致。
 */
interface NettyByteBufReader {

    /**
     * 读取一个数据包的原始字节并生成摘要。
     *
     * @param message pipeline 上传递的消息对象（Netty 上是 `ByteBuf`）。
     * @param platformId 平台标识，用于拼 `fallbackPacketType`。
     * @param direction 方向，用于拼 `fallbackPacketType`。
     * @param maxPayloadBytes 候选载荷上限，超出部分仍计入长度与摘要但不保留。
     * @return 读取结果；`message` 不是 `ByteBuf` 或不可读时返回 null。
     */
    fun read(
        message: Any,
        platformId: String,
        direction: PacketDirection,
        maxPayloadBytes: Int,
    ): NettyRawPacketCapture?

    /**
     * 取证存储关闭期间的轻量读取：只取长度与回退类型判别所需的 VarInt 头部字节。
     *
     * 此时逐包明细不会入队（enqueue 恒 false），摘要与候选载荷纯属被丢弃的计算。
     * 返回值中 `sha256` 为空字符串、`candidatePayload` 为空数组；长度与
     * `fallbackPacketType` 必须与 [read] 完全一致。流量聚合与包类型配对语义不受影响。
     */
    fun readLightweight(
        message: Any,
        platformId: String,
        direction: PacketDirection,
    ): NettyRawPacketCapture?
}
