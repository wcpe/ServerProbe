package top.wcpe.mc.plugin.serverprobe.e2e.folia

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bukkit.configuration.file.YamlConfiguration
import top.wcpe.mc.plugin.serverprobe.api.ServerProbeAPI
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionMetrics
import top.wcpe.mc.plugin.serverprobe.e2e.ReadApiConsumer
import top.wcpe.mc.plugin.serverprobe.e2e.ScenarioResultWriter
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

/** 在独立线程抓取两个真实回环端点，与同一采集周期内的公开快照逐字段核对。 */
internal object FoliaRegionExports {
    private const val LOOPBACK = "127.0.0.1"
    private const val CONNECT_TIMEOUT_MS = 2_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val SNAPSHOT_ATTEMPTS = 3
    private const val MILLIS_PER_SECOND = 1_000.0
    private const val PREFIX = "serverprobe_folia_observed_region_"
    private const val SERVER_STATUS =
        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"server_status","arguments":{}}}"""
    private val label = Regex("(\\w+)=\"((?:\\\\.|[^\"\\\\])*)\"")

    fun verify(configFile: File, pair: ReadApiConsumer.FoliaRegionPair, writer: ScenarioResultWriter): Long {
        val config = YamlConfiguration.loadConfiguration(configFile)
        val api = ServerProbeAPI.read()
        repeat(SNAPSHOT_ATTEMPTS) {
            val snapshot = checkNotNull(api.latestSnapshot()) { "Folia 公开快照丢失" }
            val metrics = request(config, "metrics", "token")
            val response = request(config, "mcp", "secret", SERVER_STATUS)
            // 抓取跨过了采集边界就重取，绝不拿上一轮实体数、区块数或耗时作比较。
            if (api.latestSnapshot()?.timestampMs != snapshot.timestampMs) return@repeat
            val status = statusSnapshot(response)
            check(status["timestampMs"].asLong == snapshot.timestampMs) { "MCP 返回的快照与公开快照不同步" }
            val regions = status.getAsJsonObject("server").getAsJsonArray("observedRegions").map { it.asJsonObject }
            val samples = metrics.lineSequence().filter { it.startsWith(PREFIX) }.map(::parseSample).toList()
            for ((role, original) in listOf("target" to pair.target, "control" to pair.control)) {
                val current = snapshot.server.observedRegions.singleOrNull {
                    it.worldName == original.worldName && it.foliaRegionId == original.foliaRegionId &&
                        it.regionSequence == original.regionSequence && it.isObserved
                } ?: error("公开快照未找到唯一的 $role 区域")
                val region = regions.singleOrNull { it.matches(current) } ?: error("MCP 未找到唯一的 $role 区域")
                verifyFields(role, current, region, samples.filter { it.matches(current) }, writer)
            }
            return snapshot.timestampMs
        }
        error("连续 $SNAPSHOT_ATTEMPTS 次抓取均跨越 Folia 采集周期")
    }

    private fun request(config: YamlConfiguration, path: String, key: String, body: String? = null): String {
        check(config.getString("$path.host") == LOOPBACK) { "$path 未配置为本机回环" }
        val port = config.getInt("$path.port")
        val token = checkNotNull(config.getString("$path.$key")?.takeIf { it.isNotBlank() }) { "$path 缺少临时凭据" }
        val connection = URL("http://$LOOPBACK:$port/$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            check(connection.responseCode == HttpURLConnection.HTTP_OK) { "/$path 返回 HTTP ${connection.responseCode}" }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun statusSnapshot(response: String): JsonObject {
        val rpc = JsonParser.parseString(response).asJsonObject
        check(!rpc.has("error") && rpc["id"].asInt == 1) { "MCP server_status 调用失败：${rpc["error"]}" }
        val content = rpc.getAsJsonObject("result").getAsJsonArray("content").single().asJsonObject
        check(content["type"].asString == "text") { "MCP server_status 未返回文本结果" }
        return JsonParser.parseString(content["text"].asString).asJsonObject.getAsJsonObject("latestMetricSnapshot")
    }

    private fun JsonObject.matches(region: ObservedRegionMetrics): Boolean =
        get("worldName").asString == region.worldName && get("foliaRegionId").asLong == region.foliaRegionId &&
            get("regionSequence").asLong == region.regionSequence && get("observed").asBoolean &&
            get("centerChunkX").asInt == region.centerChunkX && get("centerChunkZ").asInt == region.centerChunkZ

    private data class Sample(val name: String, val labels: Map<String, String>, val value: Double) {
        fun matches(region: ObservedRegionMetrics): Boolean =
            labels["world"] == region.worldName && labels["folia_region_id"] == region.foliaRegionId.toString() &&
                labels["region"] == region.regionSequence.toString() && labels["observed"] == "true" &&
                labels["chunk_x"] == region.centerChunkX.toString() && labels["chunk_z"] == region.centerChunkZ.toString()
    }

    private fun parseSample(line: String): Sample {
        val name = line.substringBefore('{').removePrefix(PREFIX)
        val labels = label.findAll(line).associate { it.groupValues[1] to it.groupValues[2] }
        return Sample(name, labels, line.substringAfterLast('}').trim().toDouble())
    }

    private data class Values(val metrics: Double, val mcp: Double)

    private fun verifyFields(
        role: String,
        region: ObservedRegionMetrics,
        status: JsonObject,
        samples: List<Sample>,
        writer: ScenarioResultWriter,
    ) {
        fun field(key: String, expected: Number?, name: String, quantile: String? = null): Values {
            val api = checkNotNull(expected) { "公开快照缺少 $role.$key" }.toDouble()
            val metrics = samples.singleOrNull { it.name == name && it.labels["quantile"] == quantile }?.value
                ?: error("/metrics 缺少或重复 $role.$key")
            val mcp = status[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
                ?: error("MCP 缺少数值 $role.$key")
            val scaled = if (name == "mspt_seconds") api / MILLIS_PER_SECOND else api
            writer.assertTrue("folia.metrics.$role.$key", api.isFinite() && api > 0 && metrics == scaled, "$metrics != $scaled")
            writer.assertTrue("folia.mcp.$role.$key", api.isFinite() && api > 0 && mcp == api, "$mcp != $api")
            return Values(metrics, mcp)
        }
        field("playerCount", region.playerCount, "players")
        field("entityCount", region.entityCount, "entities")
        field("chunkCount", region.chunkCount, "chunks")
        field("sampleCount", region.sampleCount, "samples")
        field("tpsAvg", region.tpsAvg, "tps", "avg")
        val t95 = field("tpsP95", region.tpsP95, "tps", "p95")
        val t99 = field("tpsP99", region.tpsP99, "tps", "p99")
        field("msptAvg", region.msptAvg, "mspt_seconds", "avg")
        val m95 = field("msptP95", region.msptP95, "mspt_seconds", "p95")
        val m99 = field("msptP99", region.msptP99, "mspt_seconds", "p99")
        writer.assertTrue("folia.metrics.$role.order", t95.metrics >= t99.metrics && m95.metrics <= m99.metrics)
        writer.assertTrue("folia.mcp.$role.order", t95.mcp >= t99.mcp && m95.mcp <= m99.mcp)
    }
}
