package top.wcpe.mc.plugin.serverprobe.core.json

import taboolib.library.configuration.ConfigurationSection
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type

/**
 * 默认 JSON 适配器实现：编码用 **Gson**（Google 的标准 JSON 库，随发行 Jar 内置），
 * 解析用 TabooLib 运行时自带的 nightconfig——两端都是久经考验的三方实现，
 * 本类不手写任何序列化/转义逻辑。
 *
 * ## 为什么是 Gson 而不是 nightconfig 写出
 *
 * nightconfig 的 `ConfigurationSection.set(String, Object)` 把键里的 `.` 当成**层级分隔符**，
 * 于是 `{"plugins/Foo/config.yml": {...}}` 会被写成 `{"plugins/Foo/config": {"yml": {...}}}`——
 * JSON 对象的键按定义是字面量，不带任何路径语义（配置重载规格 §3.7 要求键就是路径原文）。
 * 而 `Configuration.serialize` 对着 `listOf(...)` 这类 Java 集合逐字段 `setAccessible` 反射，
 * 在 JDK 17+ 的强封装下直接抛 `InaccessibleObjectException`。
 * Gson 对 Map/集合/数组有**原生语义**：Map 键永远按字面写出、集合按数组写出、
 * 字符串转义与控制字符处理由库保证，这三件事恰好就是当初不得不手写的原因。
 *
 * ## 路径分工
 *
 * - Map / 集合 / 数组（含任意嵌套）→ `gson.toJson`：字面键、标准转义；
 * - 数据类对象 → `gsonDataObject.toJson`。Gson 反射序列化时对象**内部任意深度的嵌套
 *   Map 都按字面键写出**，这正是 issue #73 的修复点：此前 `Configuration.serialize`
 *   递归到对象内部 Map 字段时会把键里的 `.` 当层级分隔符分裂（`{"foo.bar": true}`
 *   写成 `{"foo": {"bar": true}}`），而手工路径只能在顶层拦截、进入 serialize 即失控。
 *
 * 数据类路径用**未开 serializeNulls 的独立实例**：nightconfig 的 ObjectConverter 对 null
 * 字段一律省略不写，落盘模型（`MetricSnapshot.proxy` 等，见字段注释）的向后兼容契约
 * 就是「为 null 则字段缺席」；两处实例除此项外行为一致，Gson 实例线程安全可共享。
 *
 * 编码路径由此整体脱离 nightconfig：裸单测类路径不再有 `NoClassDefFoundError`，
 * 序列化正确性可直接由单元测试守住。
 */
object ConfigJsonCodec : JsonCodec {

    /** 顶层 Map/集合/数组路径：保留显式 null（serverops 回执契约要求字段出席）。 */
    private val gson = com.google.gson.GsonBuilder().serializeNulls().create()

    /** 数据类对象路径：省略 null 字段，与既有落盘格式（nightconfig 语义）保持一致。 */
    private val gsonDataObject = com.google.gson.GsonBuilder().create()

    override fun encode(value: Any?): String = when (value) {
        null -> "null"
        is Map<*, *>, is Collection<*>, is Array<*> -> gson.toJson(value)
        else -> gsonDataObject.toJson(value)
    }

    override fun parse(json: String): JsonObject =
        ConfigJsonObject(Configuration.loadFromString(json, Type.JSON_MINIMAL))
}

/**
 * 把 TabooLib [ConfigurationSection] 包装为库无关的只读 [JsonObject]，按键取字段委托给底层 section。
 */
internal class ConfigJsonObject(private val section: ConfigurationSection) : JsonObject {

    override fun getRaw(key: String): Any? = section.get(key)

    override fun getString(key: String, default: String): String = section.getString(key) ?: default

    override fun getInt(key: String, default: Int): Int = section.getInt(key, default)

    override fun getLong(key: String, default: Long): Long = section.getLong(key, default)

    override fun getDouble(key: String, default: Double): Double = section.getDouble(key, default)

    override fun getBoolean(key: String, default: Boolean): Boolean = section.getBoolean(key, default)

    override fun getStringList(key: String): List<String> = section.getStringList(key)

    override fun contains(key: String): Boolean = section.contains(key)

    override fun getObject(key: String): JsonObject? =
        section.getConfigurationSection(key)?.let(::ConfigJsonObject)

    override fun toMap(): Map<String, Any?> = sectionToMap(section)

    /** 把 section 逐键还原为 Map；嵌套 section 递归展开，保持键顺序。 */
    private fun sectionToMap(section: ConfigurationSection): Map<String, Any?> {
        val values = LinkedHashMap<String, Any?>()
        for (key in section.getKeys(false)) {
            values[key] = plainValue(section.get(key))
        }
        return values
    }

    /** 嵌套 section 递归还原，其余标量/列表原样返回。 */
    private fun plainValue(value: Any?): Any? = when (value) {
        is ConfigurationSection -> sectionToMap(value)
        is List<*> -> value.map(::plainValue)
        else -> value
    }
}
