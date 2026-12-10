package top.wcpe.mc.plugin.serverprobe.core.mcp

import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketRecord
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.api.ProbeReadApi
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.Service

/**
 * 网络取证分页查询 MCP 工具（FR-50 深钻数据面）。
 *
 * 查询能力与 Web 面板同源（`ProbeReadApi.queryNetworkPackets`），契约对齐
 * `NetworkPacketQuery`：时间范围必填防全表扫描、单页上限 100、游标分页。
 * 输出字段显式映射，保证 MCP 消费方拿到的是文档化的稳定契约而非序列化实现细节。
 */
@Service
class ForensicsQueryToolProvider : McpToolProvider {

    @Inject
    lateinit var mcpToolProviderRegistry: McpToolProviderRegistry

    @Inject
    lateinit var readApi: ProbeReadApi

    @PostConstruct
    fun register() {
        mcpToolProviderRegistry.register(this)
    }

    override fun tools(): List<McpTool> = TOOLS

    override fun call(name: String, arguments: JsonObject?): Map<String, Any?> = when (name) {
        NETWORK_FORENSICS_QUERY -> forensicsQuery(arguments)
        NETWORK_FORENSICS_STATUS -> forensicsStatus()
        else -> throw IllegalArgumentException("未找到 MCP 工具")
    }

    private fun forensicsStatus(): Map<String, Any?> {
        val status = readApi.networkForensicsStatus()
        return linkedMapOf(
            "available" to status.available,
            "unavailableReason" to status.unavailableReason,
            "droppedRecords" to status.droppedRecords,
        )
    }

    private fun forensicsQuery(arguments: JsonObject?): Map<String, Any?> {
        requireNotNull(arguments) { "network_forensics_query 缺少查询参数" }
        val sinceMs = arguments.getRaw("sinceMs")?.toString()?.toLongOrNull()
        val untilMs = arguments.getRaw("untilMs")?.toString()?.toLongOrNull()
        require(sinceMs != null && untilMs != null) { "sinceMs/untilMs 为必填（防全表扫描）" }
        val direction = arguments.getString("direction")?.trim()?.takeIf(String::isNotBlank)?.let {
            runCatching { PacketDirection.valueOf(it.uppercase()) }.getOrNull()
                ?: require(false) { "direction 只能是 INGRESS/EGRESS" }.let { null }
        }
        val limit = arguments.getRaw("limit")?.toString()?.toIntOrNull() ?: DEFAULT_LIMIT
        val query = NetworkPacketQuery.builder()
            .sinceMs(sinceMs)
            .untilMs(untilMs)
            .direction(direction)
            .packetType(arguments.getString("packetType")?.trim()?.takeIf(String::isNotBlank))
            .channel(arguments.getString("channel")?.trim()?.takeIf(String::isNotBlank))
            .playerUuid(arguments.getString("playerUuid")?.trim()?.takeIf(String::isNotBlank))
            .playerName(arguments.getString("playerName")?.trim()?.takeIf(String::isNotBlank))
            .ip(arguments.getString("ip")?.trim()?.takeIf(String::isNotBlank))
            .cursorCapturedAtMs(arguments.getRaw("cursorCapturedAtMs")?.toString()?.toLongOrNull())
            .cursorId(arguments.getRaw("cursorId")?.toString()?.toLongOrNull())
            .limit(limit)
            .build()
        val page = readApi.queryNetworkPackets(query)
        return linkedMapOf(
            "count" to page.records.size,
            "records" to page.records.map(::recordMap),
            "hasNextPage" to page.hasNextPage,
            "nextCursorCapturedAtMs" to page.nextCursorCapturedAtMs,
            "nextCursorId" to page.nextCursorId,
        )
    }

    /** 单条记录的稳定契约映射——字段名与 docs/MCP.md 一致，不依赖 bean 序列化细节。 */
    private fun recordMap(record: NetworkPacketRecord): Map<String, Any?> = linkedMapOf(
        "id" to record.id,
        "capturedAtMs" to record.capturedAtMs,
        "direction" to record.direction?.name,
        "playerUuid" to record.playerUuid,
        "playerName" to record.playerName,
        "ip" to record.ip,
        "packetType" to record.packetType,
        "channel" to record.channel,
        "length" to record.originalLength,
        "sha256" to record.payloadSha256,
        "payloadBase64" to record.payloadBase64,
        "payloadSaved" to record.payloadCaptured,
        "payloadTruncated" to record.payloadTruncated,
    )

    private companion object {
        const val NETWORK_FORENSICS_QUERY = "network_forensics_query"
        const val NETWORK_FORENSICS_STATUS = "network_forensics_status"
        const val DEFAULT_LIMIT = 50

        val TOOLS = listOf(
            McpTool(
                NETWORK_FORENSICS_QUERY,
                "游标分页查询网络包取证记录（时间范围必填；按捕获时间倒序；最多 100 条/页）",
                mapOf(
                    "sinceMs" to mapOf("type" to "number", "description" to "时间范围下界 epoch 毫秒（必填，含）"),
                    "untilMs" to mapOf("type" to "number", "description" to "时间范围上界 epoch 毫秒（必填，含）"),
                    "direction" to mapOf("type" to "string", "description" to "方向过滤 INGRESS/EGRESS"),
                    "packetType" to mapOf("type" to "string", "description" to "包类型精确过滤"),
                    "channel" to mapOf("type" to "string", "description" to "Plugin Message 频道精确过滤"),
                    "playerUuid" to mapOf("type" to "string", "description" to "玩家 UUID 精确过滤"),
                    "playerName" to mapOf("type" to "string", "description" to "玩家名精确过滤"),
                    "ip" to mapOf("type" to "string", "description" to "完整对端 IP 精确过滤"),
                    "cursorCapturedAtMs" to mapOf("type" to "number", "description" to "上一页末条捕获时间（翻页时与 cursorId 成对传）"),
                    "cursorId" to mapOf("type" to "number", "description" to "上一页末条记录 id"),
                    "limit" to mapOf("type" to "number", "description" to "单页条数 1-100，默认 50"),
                ),
                usageExample = "{\"sinceMs\":0,\"untilMs\":9999999999999,\"limit\":20}",
                workflow = "同步调用；取证未开启时按 ProbeReadApi 不可用语义返回空页或抛出中文说明",
                outputFields = mapOf(
                    "records" to "倒序记录列表（含 id/capturedAtMs/direction/player/packetType/channel/length/sha256/payloadBase64 等）",
                    "hasNextPage" to "是否还有下一页",
                    "nextCursorCapturedAtMs" to "下一页游标时间（与 nextCursorId 成对回传）",
                    "nextCursorId" to "下一页游标 id",
                ),
            ),
            McpTool(
                NETWORK_FORENSICS_STATUS,
                "读取网络取证存储可用性与丢弃计数",
                usageExample = "{}",
                workflow = "同步调用",
                outputFields = mapOf(
                    "available" to "存储是否可用",
                    "unavailableReason" to "不可用原因（可用时为 null）",
                    "droppedRecords" to "队列满丢弃的记录数",
                ),
            ),
        )
    }
}
