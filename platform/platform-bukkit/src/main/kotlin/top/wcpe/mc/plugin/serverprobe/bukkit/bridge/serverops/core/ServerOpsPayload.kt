package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import top.wcpe.mc.plugin.serverprobe.core.json.Json
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject

/**
 * `serverops` 动作的入参读取器。
 *
 * 业务桥把 payload 原样交给 Provider，解析与校验都在这一层做：缺失、类型不符一律抛
 * [ServerOpsFailure.invalid]，让上游拿到可读原因，而不是「动作执行失败」这种无从下手的提示。
 */
internal object ServerOpsPayload {

    /** 空 payload 按空对象处理（桥约定）。 */
    fun parse(json: String): JsonObject = Json.parse(json.ifBlank { "{}" })

    /** 取必填字符串；去掉首尾空白后为空视为缺失。 */
    fun requireString(payload: JsonObject, key: String): String {
        if (!payload.contains(key)) throw ServerOpsFailure.invalid("缺少参数 $key")
        val value = payload.getString(key).trim()
        if (value.isEmpty()) throw ServerOpsFailure.invalid("参数 $key 不能为空")
        return value
    }

    /** 取可选字符串；缺失返回 null，空串视为未给出。 */
    fun optionalString(payload: JsonObject, key: String): String? {
        if (!payload.contains(key)) return null
        return payload.getString(key).trim().ifEmpty { null }
    }

    /** 取可选布尔；缺失返回 null。 */
    fun optionalBoolean(payload: JsonObject, key: String): Boolean? {
        if (!payload.contains(key)) return null
        return payload.getBoolean(key, false)
    }

    /** 取可选整数；缺失返回 null，越界抛可读失败。 */
    fun optionalInt(payload: JsonObject, key: String, min: Int, max: Int): Int? {
        if (!payload.contains(key)) return null
        val value = payload.getInt(key, Int.MIN_VALUE)
        if (value == Int.MIN_VALUE) throw ServerOpsFailure.invalid("参数 $key 必须是整数")
        if (value < min || value > max) throw ServerOpsFailure.invalid("参数 $key 必须在 $min..$max 之间")
        return value
    }

    /** 取可选长整数；缺失返回 null，越界抛可读失败。 */
    fun optionalLong(payload: JsonObject, key: String, min: Long, max: Long): Long? {
        if (!payload.contains(key)) return null
        val value = payload.getLong(key, Long.MIN_VALUE)
        if (value == Long.MIN_VALUE) throw ServerOpsFailure.invalid("参数 $key 必须是整数")
        if (value < min || value > max) throw ServerOpsFailure.invalid("参数 $key 必须在 $min..$max 之间")
        return value
    }

    /** 取可选小数；缺失返回 null。 */
    fun optionalDouble(payload: JsonObject, key: String): Double? {
        if (!payload.contains(key)) return null
        val value = payload.getDouble(key, Double.NaN)
        if (value.isNaN()) throw ServerOpsFailure.invalid("参数 $key 必须是数字")
        return value
    }
}
