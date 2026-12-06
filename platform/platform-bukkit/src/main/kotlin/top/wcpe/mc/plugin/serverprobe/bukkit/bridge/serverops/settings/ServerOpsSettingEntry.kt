package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

/**
 * 一条运行中设置项（服务器级与世界级共用）。
 *
 * ## 为什么独立成共享结构
 *
 * [ServerOpsRuntimeSettings] 与 [ServerOpsWorldSettings] 产出的是**同一个**七键设置项结构
 * （key/label/value/type/editable/hint/options）——面板按同一张表渲染两侧，键集合在编译期固定，
 * 按强类型规范必须用 data class 承载，且只能定义一次（否则两侧漂移出两套「差不多」的键）。
 *
 * ## 字段与 JSON 键逐字一致
 *
 * 字段名即线上契约键名（camelCase → 同名 JSON 键），由 ServerOpsJson 的显式 writer 逐字段展开
 * 产出的字节与旧 `linkedMapOf` 完全一致；重命名字段会编译失败而不是静默改键。
 *
 * [value] 是真实的多态值位（String/Int/Boolean/Long 都可能），保留 `Any?`——
 * 序列化按实际类型输出；为 null 时输出 `"key":null`（taboolib 版 ObjectConverter
 * 对 null 字段照常 `set(path, null)`，与旧 Map 写 `null` 的字节一致）。
 */
internal data class ServerOpsSettingEntry(
    val key: String,
    val label: String,
    val value: Any?,
    val type: String,
    val editable: Boolean,
    val hint: String = "",
    val options: List<String> = emptyList(),
)
