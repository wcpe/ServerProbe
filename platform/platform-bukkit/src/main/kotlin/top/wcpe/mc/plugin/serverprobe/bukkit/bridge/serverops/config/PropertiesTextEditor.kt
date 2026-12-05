package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/**
 * 注释保留的 `.properties` 文本编辑器（`server.properties` 用）。
 *
 * 与 [YamlTextEditor] 同目的：只改命中行，注释与顺序原样保留。`.properties` 的语法比 YAML
 * 简单，但不能假设每行都是 `key=value`——Bukkit 与运维手写的文件里 `key: value` 同样常见，
 * 因此分隔符取第一个 `=` 或 `:`。
 */
@Suppress("LoopWithTooManyJumpStatements")
// 行扫描器需要「跳过注释行 + 到达上限即停」两个跳转，理由同 YamlTextEditor。
internal class PropertiesTextEditor(text: String) {

    private val lines: MutableList<String> = text.split('\n').toMutableList()

    /** 一行配置项。 */
    data class Entry(val path: String, val value: String, val kind: String)

    /** 展开为配置项；忽略注释与空行。 */
    fun entries(limit: Int): List<Entry> {
        val result = ArrayList<Entry>()
        for (line in lines) {
            if (result.size >= limit) break
            val pair = split(line) ?: continue
            result.add(Entry(pair.first, pair.second, kindOf(pair.second)))
        }
        return result
    }

    /** 写入一个键；返回 true 表示新建（原本不存在）。 */
    fun set(key: String, value: String): Boolean {
        requireKey(key)
        val index = indexOf(key)
        val line = key + "=" + value
        if (index >= 0) {
            lines[index] = line
            return false
        }
        lines.add(line)
        return true
    }

    /** 删除一个键；返回是否真的删掉了。 */
    fun remove(key: String): Boolean {
        requireKey(key)
        val index = indexOf(key)
        if (index < 0) return false
        lines.removeAt(index)
        return true
    }

    /** 渲染回文本。 */
    fun render(): String = lines.joinToString("\n")

    private fun indexOf(key: String): Int {
        for (index in lines.indices) {
            val pair = split(lines[index]) ?: continue
            if (pair.first == key) return index
        }
        return -1
    }

    private fun requireKey(key: String) {
        if (key.isBlank() || key.contains('=') || key.contains('\n')) {
            throw ServerOpsFailure.invalid("非法的配置键：$key")
        }
    }

    companion object {
        /** 拆出键值；注释/空行/无分隔符返回 null。 */
        private fun split(line: String): Pair<String, String>? {
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) return null
            val equals = trimmed.indexOf('=')
            val colon = trimmed.indexOf(':')
            val separator = when {
                equals < 0 -> colon
                colon < 0 -> equals
                else -> minOf(equals, colon)
            }
            if (separator <= 0) return null
            return trimmed.substring(0, separator).trim() to trimmed.substring(separator + 1).trim()
        }

        private fun kindOf(value: String): String = when {
            value.equals("true", true) || value.equals("false", true) -> "boolean"
            value.toLongOrNull() != null || value.toDoubleOrNull() != null -> "number"
            value.isEmpty() -> "empty"
            else -> "string"
        }
    }
}
