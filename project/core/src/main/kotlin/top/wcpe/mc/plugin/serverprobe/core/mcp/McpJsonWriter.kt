package top.wcpe.mc.plugin.serverprobe.core.mcp

import java.lang.reflect.Array
import java.util.IdentityHashMap

/** MCP 响应专用 JSON 写入器，避免配置序列化器处理嵌套响应时中断 HTTP 输出。 */
internal object McpJsonWriter {

    fun encode(value: Any?): String = StringBuilder().also { write(it, value, IdentityHashMap(), 0) }.toString()

    private fun write(output: StringBuilder, value: Any?, visited: IdentityHashMap<Any, Unit>, depth: Int) {
        when (value) {
            null -> output.append(NULL)
            is CharSequence, is Char, is Enum<*> -> string(output, value.toString())
            is Boolean -> output.append(value)
            is Number -> number(output, value)
            is Map<*, *> -> objectValue(output, value, visited, depth)
            is Iterable<*> -> arrayValue(output, value.asSequence(), visited, depth)
            else -> if (value.javaClass.isArray) {
                arrayValue(output, arraySequence(value), visited, depth)
            } else {
                // bean 走 Gson 树序列化：序列化框架属禁反射规则的豁免形态（与 Jackson 同理，
                // 规则禁止的是业务代码手写反射），且 Gson 已是落盘编解码的仓内标准库。
                // 树节点逐层展开复用本写入器的深度/环/条目护栏，数字保持原始精度格式。
                writeJsonElement(output, GSON.toJsonTree(value), visited, depth)
            }
        }
    }

    /** 递归展开 Gson 树节点：对象/数组走与 Map/Iterable 相同的护栏，数字用原始文本不保精度失真。 */
    private fun writeJsonElement(
        output: StringBuilder,
        element: com.google.gson.JsonElement?,
        visited: IdentityHashMap<Any, Unit>,
        depth: Int,
    ) {
        when {
            element == null || element.isJsonNull -> output.append(NULL)
            element.isJsonObject -> {
                val obj = element.asJsonObject
                if (depth >= MAX_DEPTH || visited.put(obj, Unit) != null) {
                    output.append(NULL)
                    return
                }
                try {
                    output.append('{')
                    obj.entrySet().asSequence().take(MAX_ITEMS).forEachIndexed { index, entry ->
                        if (index > 0) output.append(',')
                        string(output, entry.key)
                        output.append(':')
                        writeJsonElement(output, entry.value, visited, depth + 1)
                    }
                    output.append('}')
                } finally {
                    visited.remove(obj)
                }
            }
            element.isJsonArray -> {
                output.append('[')
                element.asJsonArray.asSequence().take(MAX_ITEMS).forEachIndexed { index, item ->
                    if (index > 0) output.append(',')
                    writeJsonElement(output, item, visited, depth + 1)
                }
                output.append(']')
            }
            else -> {
                val primitive = element.asJsonPrimitive
                when {
                    primitive.isBoolean -> output.append(if (primitive.asBoolean) "true" else "false")
                    primitive.isNumber -> number(output, primitive.asNumber)
                    else -> string(output, primitive.asString)
                }
            }
        }
    }

    /** 共享 Gson 实例：线程安全（官方保证），仅用于 bean 树的序列化出口。 */
    private val GSON = com.google.gson.Gson()

    private fun objectValue(output: StringBuilder, value: Map<*, *>, visited: IdentityHashMap<Any, Unit>, depth: Int) {
        cycleOrDepth(output, value, visited, depth) { nextDepth ->
            output.append('{')
            value.entries.take(MAX_ITEMS).forEachIndexed { index, entry ->
                if (index > 0) output.append(',')
                string(output, entry.key.toString())
                output.append(':')
                write(output, entry.value, visited, nextDepth)
            }
            output.append('}')
        }
    }

    private fun arrayValue(output: StringBuilder, values: Sequence<*>, visited: IdentityHashMap<Any, Unit>, depth: Int) {
        output.append('[')
        values.take(MAX_ITEMS).forEachIndexed { index, item ->
            if (index > 0) output.append(',')
            write(output, item, visited, depth + 1)
        }
        output.append(']')
    }

    private fun cycleOrDepth(
        output: StringBuilder,
        value: Any,
        visited: IdentityHashMap<Any, Unit>,
        depth: Int,
        body: (Int) -> Unit,
    ) {
        if (depth >= MAX_DEPTH || visited.put(value, Unit) != null) {
            output.append(NULL)
            return
        }
        try {
            body(depth + 1)
        } finally {
            visited.remove(value)
        }
    }

    private fun arraySequence(value: Any): Sequence<Any?> = sequence {
        for (index in 0 until Array.getLength(value)) yield(Array.get(value, index))
    }

    private fun number(output: StringBuilder, value: Number) {
        val text = value.toString()
        if (text == "NaN" || text == "Infinity" || text == "-Infinity") output.append(NULL) else output.append(text)
    }

    private fun string(output: StringBuilder, value: String) {
        output.append('"')
        // 批量段拷贝：绝大多数字符无需转义，逐字符 append 在高压 MCP 流量下是实测第一热点
        // （arthas profiler 6.58%）。改为扫描转义点、段间 arraycopy，无转义串全程零逐字符拷贝。
        var segmentStart = 0
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char < ' ' || char == '"' || char == '\\') {
                if (index > segmentStart) output.append(value, segmentStart, index)
                appendEscaped(output, char)
                segmentStart = index + 1
            }
            index++
        }
        if (value.length > segmentStart) output.append(value, segmentStart, value.length)
        output.append('"')
    }

    /** 单个必转义字符的写出（string 的复杂度拆解，只在转义点调用）。 */
    private fun appendEscaped(output: StringBuilder, char: Char) {
        when (char) {
            '"' -> output.append("\\\"")
            '\\' -> output.append("\\\\")
            '\b' -> output.append("\\b")
            '\u000C' -> output.append("\\f")
            '\n' -> output.append("\\n")
            '\r' -> output.append("\\r")
            '\t' -> output.append("\\t")
            else -> {
                val hex = char.code.toString(16).padStart(4, '0')
                output.append("\\u").append(hex)
            }
        }
    }

    private const val NULL = "null"
    private const val MAX_DEPTH = 16
    /** 集合/对象序列化项数上限；McpControlPlane 据此提示输出截断。 */
    internal const val MAX_ITEMS = 256
}
