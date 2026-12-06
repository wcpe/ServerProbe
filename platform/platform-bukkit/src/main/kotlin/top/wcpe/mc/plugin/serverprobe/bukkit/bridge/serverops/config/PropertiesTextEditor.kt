package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import java.io.StringReader
import java.util.Properties

/**
 * `.properties` 配置编辑器，解析与写出全部委托 **`java.util.Properties`**（JDK 标准库），
 * 本类不手写任何 properties 语法处理。
 *
 * ## 语义代价（如实告知，与 [YamlTextEditor] 同一权衡）
 *
 * 标准库路线不保留注释、空行与键序：写盘后文件按 `Properties.store` 规范化
 * （含标准转义与文件头注释行）。写前的 `.bak-` 备份仍在，需要原文可随时回滚。
 */
internal class PropertiesTextEditor(text: String) {

    private val properties = Properties()

    init {
        properties.load(StringReader(text))
    }

    /** 一行配置项。 */
    data class Entry(val path: String, val value: String, val kind: String)

    /** 展开为配置项（键序按字典序——标准库不保序）。 */
    fun entries(limit: Int): List<Entry> =
        properties.stringPropertyNames()
            .sorted()
            .take(limit)
            .map { key ->
                val value = properties.getProperty(key).orEmpty()
                Entry(key, value, kindOf(value))
            }

    /** 写入一个键；返回 true 表示新建（原本不存在）。 */
    fun set(key: String, value: String): Boolean {
        requireKey(key)
        val created = !properties.containsKey(key)
        properties.setProperty(key, value)
        return created
    }

    /** 删除一个键；返回是否真的删掉了。 */
    fun remove(key: String): Boolean {
        requireKey(key)
        return properties.remove(key) != null
    }

    /**
     * 渲染回文本。必须走 `store(OutputStream)` 而不是 Writer 变体：只有字节流变体
     * 才会把非 ISO-8859-1 字符写成标准 `\uXXXX` 转义；Writer 变体原样输出字符，
     * 按 `.properties` 规范读写的旧版服务端会把中文 MOTD 一类值读成乱码。
     * 返回值是按 ISO-8859-1 一一映射的字符序列，写盘侧用同一字符集即可还原字节。
     */
    fun render(): String {
        val bytes = java.io.ByteArrayOutputStream()
        properties.store(bytes, "edited by serverops")
        return String(bytes.toByteArray(), java.nio.charset.StandardCharsets.ISO_8859_1)
    }

    private fun requireKey(key: String) {
        if (key.isBlank() || key.contains('=') || key.contains('\n')) {
            throw ServerOpsFailure.invalid("非法的配置键：$key")
        }
    }

    private fun kindOf(value: String): String = when {
        value.equals("true", true) || value.equals("false", true) -> "boolean"
        value.toLongOrNull() != null || value.toDoubleOrNull() != null -> "number"
        value.isEmpty() -> "empty"
        else -> "string"
    }
}
