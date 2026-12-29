package top.wcpe.mc.plugin.serverprobe.core.bridge

import top.wcpe.mc.plugin.serverprobe.core.json.Json

/** 将采集到的玩家及业务事件编码为桥载荷。 */
internal object BridgeEventFrames {
    /** 构造玩家事件帧。 */
    fun playerEventJson(instance: String, event: String, fields: Map<String, String>): String = Json.encode(
        linkedMapOf(
            "type" to OutboundFrame.TYPE_EVENT,
            "event" to event,
            "instance" to instance,
            "timestamp" to System.currentTimeMillis(),
            "data" to fields.filterValues { it.isNotEmpty() },
        ),
    )

    /**
     * 构造业务事件帧（带 domain/dedupKey/可选 topic）。
     *
     * @param topic 与帧上的 `OutboundFrame.topic` **必须同源**——由调用方一次算出后两处写入，
     *   不允许本方法自行推导（滤镜读帧字段、对端读 payload，不一致时过滤行为无法解释）。
     */
    fun businessEventJson(
        instance: String,
        domain: String,
        dedupKey: String,
        topic: String?,
        fields: Map<String, String>,
    ): String {
        val payload = linkedMapOf<String, Any?>(
            "type" to OutboundFrame.TYPE_EVENT,
            "event" to "${domain}_change",
            "instance" to instance,
            "timestamp" to System.currentTimeMillis(),
            "domain" to domain,
            "dedupKey" to dedupKey,
        )
        // 缺失 topic = 非主题事件（与规格 §3.1 一致）。
        if (topic != null) payload["topic"] = topic
        payload["data"] = fields.filterValues { it.isNotEmpty() }
        return Json.encode(payload)
    }
}
