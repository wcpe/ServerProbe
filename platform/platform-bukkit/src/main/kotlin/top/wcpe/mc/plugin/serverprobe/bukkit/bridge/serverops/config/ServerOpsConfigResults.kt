package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

/**
 * `serverops` 配置域的返回结构（强类型化，替代原先的 `linkedMapOf` 拼装）。
 *
 * 字段名与线上 JSON 键逐字一致（camelCase → 同名键），序列化字节不变。
 * 键集合在编译期固定——根据强类型规范，不得用 `Map<String, Any?>` 承载。
 */

/** 单个托管文件的描述信息（catalog 列表元素 & read 的嵌入前缀）。 */
internal data class ConfigFileInfo(
    val file: String,
    val label: String,
    val relative: String,
    val format: String,
    val applies: String,
    val note: String,
    val exists: Boolean,
    val sizeBytes: Long,
    val modifiedAt: Long,
)

/**
 * `config.catalog` 的返回：各托管文件描述。
 *
 * 刻意不携带服务端根目录的绝对路径——宿主机路径会泄露真实机器用户名与目录布局，
 * 而面板定位文件只需要 [ConfigFileInfo.relative] 相对路径。
 */
internal data class ConfigCatalogResult(
    val files: List<ConfigFileInfo>,
)

/** `config.read` 的返回：文件描述 + 展开的配置项列表。 */
internal data class ConfigReadResult(
    val file: String,
    val label: String,
    val relative: String,
    val format: String,
    val applies: String,
    val note: String,
    val exists: Boolean,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val total: Int,
    val truncated: Boolean,
    val entries: List<ConfigEntry>,
)

/** `config.set` 的回执。 */
internal data class ConfigSetResult(
    val file: String,
    val key: String,
    val value: String,
    val created: Boolean,
    val applies: String,
    val backup: String,
)

/** `config.unset` 的回执。 */
internal data class ConfigUnsetResult(
    val file: String,
    val key: String,
    val removed: Boolean,
    val applies: String,
    val backup: String,
)
