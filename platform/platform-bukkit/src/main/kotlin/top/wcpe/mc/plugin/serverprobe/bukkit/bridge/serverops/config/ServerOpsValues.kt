package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/** 一条扁平化的配置项（两种格式共用）。 */
internal data class ConfigEntry(val path: String, val value: String, val kind: String)

/**
 * 配置值的「读出来怎么写回去」规则。
 *
 * 单独成对象而不是塞进存储类，是因为它只关心值的字面形态：什么时候该加引号、
 * 什么时候该原样写。这类判断一旦与文件读写混在一起，改引号规则就会碰写入流程。
 */
internal object ServerOpsValues {

    /** 按格式展开配置项。 */
    fun entries(format: ServerOpsConfigStore.Format, text: String, limit: Int): List<ConfigEntry> =
        when (format) {
            ServerOpsConfigStore.Format.YAML ->
                YamlTextEditor(text).entries(limit).map { ConfigEntry(it.path, it.value, it.kind) }
            ServerOpsConfigStore.Format.PROPERTIES ->
                PropertiesTextEditor(text).entries(limit).map { ConfigEntry(it.path, it.value, it.kind) }
        }

    /**
     * YAML 标量：数字/布尔/列表/已引号的值原样写，其余按需加双引号。
     *
     * **含换行的值一律拒绝**：值最终被拼进配置文件的某一行（`key: <值>`），换行会让
     * 一个值分裂成多条配置——即凭空往 `server.properties` / `spigot.yml` 里注入任意配置行。
     * 这条路径由面板触发，必须当作不可信输入处理。
     *
     * 选择「拒绝」而不是「转义」：YAML 的多行值需要块标量语法（`|` / `>`），编辑器按单行
     * 改写，硬转义出来的 `\n` 既不是合法 YAML 多行值、也改不回原文；而静默改写会让运维
     * 看到与自己输入不一致的内容。直接报错、让调用方显式改用受支持的单行值更诚实。
     */
    fun yamlScalar(rawValue: Any?, raw: Boolean): String {
        if (rawValue is Collection<*> || rawValue is Array<*>) {
            return yamlFlowList(rawValue)
        }
        val text = rawValue?.toString().orEmpty()
        // raw 只表示「不再加引号」，不等于「可以写多行」——换行检查对 raw 同样生效。
        rejectMultiline(text)
        if (raw) return text
        if (text.isEmpty()) return "\"\""
        val lower = text.lowercase()
        if (isSelfDelimiting(text, lower)) return text
        return if (isPlainSafe(text)) text else quote(text)
    }

    /** 已经带有 YAML 类型边界或引号的值不需要再包一层。 */
    private fun isSelfDelimiting(text: String, lower: String): Boolean =
        lower == "true" || lower == "false" || lower == "null" ||
            text.toDoubleOrNull() != null || text.startsWith("[") || text.startsWith("{") ||
            text.startsWith("\"") || text.startsWith("'")

    /** 仅含明确安全字符且不以 YAML 保留指示符开头的值才可裸写。 */
    private fun isPlainSafe(text: String): Boolean =
        text.isNotEmpty() && text.first() != '@' && text.all { it.isLetterOrDigit() || it in " ._-/@,+%" }

    /**
     * `.properties` 值：原样返回文本。
     *
     * 写出由 `java.util.Properties.store` 完成——转义（反斜杠/换行/Unicode）是标准库的
     * 职责，这里不再手写任何转义；值内换行由库写成 `\n` 转义，不会产生注入行，
     * 标准库路线下 properties 不再有 raw 语义差异。
     */
    fun propertiesValue(rawValue: Any?): String = rawValue?.toString().orEmpty()

    /**
     * 列表值交给 SnakeYAML 流式序列化：元素按需加引号、单行不换行。
     * 绝不能走 `List.toString()`——那是无引号逗号拼接，含逗号的元素
     * 重新解析时会被拆成两项，写回静默失真。
     */
    private fun yamlFlowList(rawValue: Any): String {
        val list = when (rawValue) {
            is Collection<*> -> rawValue.toList()
            else -> (rawValue as Array<*>).toList()
        }
        list.forEach { element ->
            val scalar = element == null || element is String || element is Number || element is Boolean
            if (!scalar) {
                throw ServerOpsFailure.invalid("配置列表只支持字符串/数字/布尔元素")
            }
            if (element is String) rejectMultiline(element)
        }
        val options = org.yaml.snakeyaml.DumperOptions()
        options.defaultFlowStyle = org.yaml.snakeyaml.DumperOptions.FlowStyle.FLOW
        options.splitLines = false
        return org.yaml.snakeyaml.Yaml(options).dump(list).trim()
    }

    /** 拒绝任何会跨行的值，杜绝往配置文件里注入额外配置行。 */
    private fun rejectMultiline(text: String) {
        if (text.contains('\n') || text.contains('\r')) {
            throw ServerOpsFailure.invalid("配置值不能包含换行（会注入额外配置行）")
        }
    }

    private fun quote(text: String): String =
        "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
