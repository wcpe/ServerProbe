package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import top.wcpe.mc.plugin.serverprobe.api.ProbeReadApi
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkForensicsStatus
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketPage
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketRecord
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.AggregatedMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.MetricSnapshot
import top.wcpe.mc.plugin.serverprobe.api.model.startup.StartupProfile
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject

/**
 * 网络取证分页查询 MCP 工具：必填校验、过滤参数透传、游标分页契约、记录映射稳定性。
 */
class ForensicsQueryToolProviderTest {

    private var capturedQuery: NetworkPacketQuery? = null
    private var pageToReturn: NetworkPacketPage = NetworkPacketPage.empty()

    private val fakeReadApi = object : ProbeReadApi {
        override fun latestSnapshot(): MetricSnapshot? = null
        override fun recentSnapshots(limit: Int): List<MetricSnapshot> = emptyList()
        override fun recentSnapshotsSince(sinceMs: Long): List<MetricSnapshot> = emptyList()
        override fun aggregated(windowSize: Int): AggregatedMetrics =
            AggregatedMetrics.builder().windowSampleCount(0).build()
        override fun lastStartupProfile(): StartupProfile? = null
        override fun historyStartupProfiles(limit: Int): List<StartupProfile> = emptyList()
        override fun lastStartupComparisonSummary(): String? = null

        override fun queryNetworkPackets(query: NetworkPacketQuery): NetworkPacketPage {
            capturedQuery = query
            return pageToReturn
        }

        override fun networkForensicsStatus(): NetworkForensicsStatus =
            NetworkForensicsStatus.builder().available(true).droppedRecords(3L).build()
    }

    private fun provider(): ForensicsQueryToolProvider {
        val tool = ForensicsQueryToolProvider()
        tool.readApi = fakeReadApi
        return tool
    }

    private fun arguments(values: Map<String, Any?>): JsonObject = object : JsonObject {
        override fun getRaw(key: String): Any? = values[key]
        override fun getString(key: String, default: String): String = values[key]?.toString() ?: default
        override fun getInt(key: String, default: Int): Int = (values[key] as? Number)?.toInt() ?: default
        override fun getLong(key: String, default: Long): Long = (values[key] as? Number)?.toLong() ?: default
        override fun getDouble(key: String, default: Double): Double = (values[key] as? Number)?.toDouble() ?: default
        override fun getStringList(key: String): List<String> = emptyList()
        override fun getBoolean(key: String, default: Boolean): Boolean = (values[key] as? Boolean) ?: default
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun getObject(key: String): JsonObject? = null
    }

    /** 缺少必填时间范围时抛出中文校验错误，不下发查询。 */
    @Test
    fun `缺少时间范围被中文校验拒绝`() {
        capturedQuery = null
        val error = assertThrows<IllegalArgumentException> {
            provider().call("network_forensics_query", arguments(mapOf("limit" to 10)))
        }
        assertTrue(error.message!!.contains("sinceMs"))
        assertNull(capturedQuery)
    }

    /** 全部过滤参数原样透传到查询模型，含频道与游标。 */
    @Test
    fun `过滤参数与游标完整透传`() {
        provider().call(
            "network_forensics_query",
            arguments(
                mapOf(
                    "sinceMs" to 100L, "untilMs" to 200L, "direction" to "ingress",
                    "packetType" to "PlayerChat", "channel" to "minecraft:brand",
                    "playerUuid" to "u-1", "playerName" to "张三", "ip" to "127.0.0.1",
                    "cursorCapturedAtMs" to 150L, "cursorId" to 9L, "limit" to 30,
                ),
            ),
        )
        val query = capturedQuery!!
        assertEquals(100L, query.sinceMs)
        assertEquals(200L, query.untilMs)
        assertEquals(PacketDirection.INGRESS, query.direction)
        assertEquals("PlayerChat", query.packetType)
        assertEquals("minecraft:brand", query.channel)
        assertEquals("u-1", query.playerUuid)
        assertEquals("张三", query.playerName)
        assertEquals("127.0.0.1", query.ip)
        assertEquals(150L, query.cursorCapturedAtMs)
        assertEquals(9L, query.cursorId)
        assertEquals(30, query.limit)
    }

    /** 非法方向值被中文校验拒绝。 */
    @Test
    fun `非法方向值被校验拒绝`() {
        assertThrows<IllegalArgumentException> {
            provider().call(
                "network_forensics_query",
                arguments(mapOf("sinceMs" to 1L, "untilMs" to 2L, "direction" to "SIDEWAYS")),
            )
        }
    }

    /** 分页契约字段按文档名输出；记录字段映射齐全。 */
    @Test
    fun `分页契约与记录字段映射稳定`() {
        val record = NetworkPacketRecord.builder()
            .id(7L).capturedAtMs(123L).direction(PacketDirection.EGRESS)
            .playerUuid("u").playerName("n").ip("10.0.0.1")
            .packetType("CustomPayload").channel("minecraft:brand")
            .originalLength(64).payloadSha256("ab12").payloadBase64("AAA=")
            .payloadCaptured(true).payloadTruncated(false)
            .build()
        pageToReturn = NetworkPacketPage.builder()
            .records(listOf(record)).hasNextPage(true)
            .nextCursorCapturedAtMs(123L).nextCursorId(7L)
            .build()

        val result = provider().call(
            "network_forensics_query",
            arguments(mapOf("sinceMs" to 1L, "untilMs" to 999L)),
        )
        assertEquals(1, result["count"])
        assertEquals(true, result["hasNextPage"])
        assertEquals(123L, result["nextCursorCapturedAtMs"])
        assertEquals(7L, result["nextCursorId"])
        val records = result["records"] as List<*>
        val row = records[0] as Map<*, *>
        assertEquals(7L, row["id"])
        assertEquals("EGRESS", row["direction"])
        assertEquals("minecraft:brand", row["channel"])
        assertEquals(64, row["length"])
        assertEquals("ab12", row["sha256"])
        assertEquals("AAA=", row["payloadBase64"])
        assertEquals(true, row["payloadSaved"])
        assertEquals(false, row["payloadTruncated"])
    }

    /** 状态工具输出可用性与丢弃数。 */
    @Test
    fun `状态工具输出可用性与丢弃数`() {
        val result = provider().call("network_forensics_status", null)
        assertEquals(true, result["available"])
        assertEquals(3L, result["droppedRecords"])
        assertNull(result["unavailableReason"])
    }

    /** limit 缺省时按默认页大小查询。 */
    @Test
    fun `limit 缺省走默认页大小`() {
        provider().call("network_forensics_query", arguments(mapOf("sinceMs" to 1L, "untilMs" to 2L)))
        assertEquals(50, capturedQuery!!.limit)
    }
}
