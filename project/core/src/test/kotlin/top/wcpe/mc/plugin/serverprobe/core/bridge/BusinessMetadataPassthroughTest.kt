package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionRequest
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionResult
import top.wcpe.mc.plugin.serverprobe.api.bridge.BusinessProvider
import top.wcpe.mc.plugin.serverprobe.api.bridge.DomainManifest
import top.wcpe.mc.plugin.serverprobe.api.protocol.BusinessProtocol


/**
 * 失败回执的结构化元数据端到端透传：
 * `ActionResult.metadata` → [BusinessDomainRoute] → `BridgeCommandResult.metadata` →
 * [BridgeKernel.encodeCommandResult] 帧。覆盖的是超时动作 operationId 的取数链路——
 * 面板必须能直接读 `metadata.operationId`，而不是从中文错误文本里解析。
 */
class BusinessMetadataPassthroughTest {

    /** 返回固定失败结果的 Provider，元数据可配。 */
    private class FailingProvider(private val metadata: Map<String, String>) : BusinessProvider {
        override fun domain(): String = "serverops"

        override fun manifest(): DomainManifest = TestManifests.withActions(domain(), "plugin.toggle")

        override fun dispatch(request: ActionRequest): ActionResult =
            ActionResult(false, "", "OPERATION_IN_PROGRESS", "插件启用仍在执行", metadata)
    }

    /**
     * 用 Gson 解析帧——core 的 `Json.parse` 走 nightconfig（运行期由 TabooLib 提供，
     * 裸单测类路径没有）；这里验证的是线上帧形状，用哪个库读并不重要。
     */
    private fun dataOf(frame: String): com.google.gson.JsonObject =
        com.google.gson.JsonParser.parseString(frame).asJsonObject.getAsJsonObject("data")

    private fun failureFrame(metadata: Map<String, String>): String {
        val host = BusinessHostImpl()
        try {
            host.register(FailingProvider(metadata))
            val route = BusinessDomainRoute { host }
            val command = BridgeCommand(
                action = "plugin.toggle",
                target = "",
                reason = "",
                requestId = "req-meta-1",
                domain = "serverops",
                payload = "{}",
            )
            val result = route.handle(command)
            return BridgeKernel.encodeCommandResult(command.requestId, result)
        } finally {
            host.shutdown()
        }
    }

    @Test
    @DisplayName("带元数据的失败回执帧可直接读出 operationId")
    fun failureMetadataReachesReceiptFrame() {
        val frame = failureFrame(mapOf("operationId" to "op-77"))
        val data = dataOf(frame)
        val metadata = data.getAsJsonObject(BusinessProtocol.FIELD_METADATA)

        assertEquals("op-77", metadata?.get("operationId")?.asString, "面板必须能从回执帧 metadata 直接取 operationId")
        val error = data.get(BusinessProtocol.FIELD_ERROR)?.asString.orEmpty()
        assertTrue(error.contains("[OPERATION_IN_PROGRESS]"), "人可读错误串仍带错误码前缀")
    }

    @Test
    @DisplayName("无元数据的失败回执帧不含 metadata 键")
    fun emptyMetadataKeepsFrameShape() {
        val frame = failureFrame(emptyMap())
        val data = dataOf(frame)

        assertFalse(
            data.has(BusinessProtocol.FIELD_METADATA),
            "无元数据时帧里不应出现 metadata 键，保持与旧版逐字节一致的形状",
        )
        assertEquals("req-meta-1", data.get(BusinessProtocol.FIELD_REQUEST_ID)?.asString)
    }
}
