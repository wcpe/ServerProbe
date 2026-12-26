package top.wcpe.mc.plugin.serverprobe.bukkit.forensics

import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyPacketForensicsRecorder
import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyPacketIdentity
import top.wcpe.mc.plugin.serverprobe.core.forensics.NettyRawPacketCapture

/** 连接身份与摘要沿用核心类型，避免逐包转换；脱敏前缀只在建立连接时生成。 */
internal typealias BukkitPacketIdentity = NettyPacketIdentity
internal typealias RawPacketCapture = NettyRawPacketCapture

/** 聚合与取证开关共用同一写入边界，轻量摘要在配对、溢出和卸载时一律不入队。 */
internal typealias BukkitPacketForensicsRecorder = NettyPacketForensicsRecorder
