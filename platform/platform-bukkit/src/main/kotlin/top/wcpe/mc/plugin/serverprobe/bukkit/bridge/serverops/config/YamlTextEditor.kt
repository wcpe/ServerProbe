package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/**
 * 块状 YAML 配置编辑器，解析与写出全部委托 **SnakeYAML**（服务端运行时自带的标准 YAML 库，
 * 也是 Bukkit `YamlConfiguration` 的底层实现），本类不手写任何 YAML 语法处理。
 *
 * ## 语义代价（如实告知）
 *
 * 标准库路线不保留注释、行内排版与空行：写盘后文件会被规范化（固定两空格缩进、
 * 注释丢失）。正确性（读改写往返不破坏 YAML 语义）优先于排版保留——
 * 写前的 `.bak-` 备份仍在，需要原文可随时回滚。
 *
 * ## 能力边界
 *
 * - 顶层必须是映射；锚点/多行块标量经 SnakeYAML 解析后按值规范化重写；
 * - 键路径按点号分段嵌套；找不到父级时自动补齐映射层（不补列表）。
 */
internal class YamlTextEditor(text: String) {

    private val root: LinkedHashMap<String, Any?>

    init {
        val loaded = Yaml().load<Any?>(text)
        root = when (loaded) {
            null -> LinkedHashMap()
            is Map<*, *> -> deepMap(loaded)
            else -> throw ServerOpsFailure.invalid("YAML 顶层不是映射，不支持在线编辑")
        }
    }

    /** 一条叶子配置。 */
    data class Entry(val path: String, val value: String, val kind: String)

    /** 展开为叶子条目（最多 [limit] 条）。 */
    fun entries(limit: Int): List<Entry> {
        val result = ArrayList<Entry>()
        flatten(root, "", result, limit)
        return result
    }

    /** 写入一个叶子；返回 true 表示新建（原本不存在）。 */
    fun set(path: List<String>, rawValue: String): Boolean {
        requirePath(path)
        val value = parseScalar(rawValue)
        val parent = ensureParent(path.dropLast(1))
        val key = path.last()
        val existing = parent[key]
        if (existing is Map<*, *> && (existing as Map<*, *>).isNotEmpty() && value !is Map<*, *>) {
            throw ServerOpsFailure.invalid("${path.joinToString(".")} 是一个分组，不能用标量覆盖")
        }
        val created = !parent.containsKey(key)
        parent[key] = value
        return created
    }

    /** 删除一个叶子；返回是否真的删掉了。空父级块自内向外一并清理。 */
    fun remove(path: List<String>): Boolean {
        requirePath(path)
        val chain = resolveChain(path) ?: return false
        val parent = chain.first
        if (!parent.containsKey(path.last())) return false
        parent.remove(path.last())
        pruneEmpty(chain.second)
        return true
    }

    /** 渲染回文本（SnakeYAML 块风格、两空格缩进、宽行不换行）。 */
    fun render(): String {
        if (root.isEmpty()) return "{}\n"
        val options = DumperOptions()
        options.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        options.indent = 2
        options.width = 200
        return Yaml(options).dump(root)
    }

    // ---------- 内部 ----------

    private fun flatten(map: Map<String, Any?>, prefix: String, out: MutableList<Entry>, limit: Int) {
        for ((key, value) in map) {
            if (out.size >= limit) return
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            when (value) {
                is Map<*, *> -> {
                    if (value.isEmpty()) {
                        out.add(Entry(path, "{}", "map"))
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        flatten(value as Map<String, Any?>, path, out, limit)
                    }
                }
                is List<*> -> out.add(Entry(path, formatList(value), "list"))
                null -> out.add(Entry(path, "", "empty"))
                is Boolean -> out.add(Entry(path, value.toString(), "boolean"))
                is Number -> out.add(Entry(path, value.toString(), "number"))
                else -> out.add(Entry(path, value.toString(), "string"))
            }
        }
    }

    /** 把调用方给的标量文本解析回类型化值（`true`→布尔、`[a,b]`→列表、引号串→字符串）。 */
    private fun parseScalar(rawValue: String): Any? = Yaml().load<Any?>(rawValue)

    /** 逐级取得（必要时创建）父级映射；路径撞上标量/列表时报可读错误。 */
    private fun ensureParent(parentPath: List<String>): LinkedHashMap<String, Any?> {
        var current = root
        val walked = ArrayList<String>()
        for (segment in parentPath) {
            walked.add(segment)
            when (val child = current[segment]) {
                null -> {
                    val created = LinkedHashMap<String, Any?>()
                    current[segment] = created
                    current = created
                }
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    current = child as LinkedHashMap<String, Any?>
                }
                else -> throw ServerOpsFailure.invalid("${walked.joinToString(".")} 不是块映射，不能追加子键")
            }
        }
        return current
    }

    /** 沿路径解析到叶子的父映射；任一缺失返回 null。同时返回途经的父链（供空块清理）。 */
    private fun resolveChain(
        path: List<String>,
    ): Pair<LinkedHashMap<String, Any?>, List<Pair<LinkedHashMap<String, Any?>, String>>>? {
        var current = root
        val chain = ArrayList<Pair<LinkedHashMap<String, Any?>, String>>()
        for (segment in path.dropLast(1)) {
            val child = current[segment] as? LinkedHashMap<*, *> ?: return null
            chain.add(current to segment)
            @Suppress("UNCHECKED_CAST")
            current = child as LinkedHashMap<String, Any?>
        }
        return current to chain
    }

    /** 删除叶子后自内向外清掉只剩空壳的父级块。 */
    private fun pruneEmpty(chain: List<Pair<LinkedHashMap<String, Any?>, String>>) {
        for ((parent, segment) in chain.asReversed()) {
            val child = parent[segment] as? Map<*, *> ?: return
            if (child.isNotEmpty()) return
            parent.remove(segment)
        }
    }

    private fun requirePath(path: List<String>) {
        if (path.isEmpty() || path.any { it.isBlank() }) throw ServerOpsFailure.invalid("配置键不能为空")
    }

    private fun formatList(values: List<*>): String =
        values.joinToString(", ", "[", "]") { it?.toString() ?: "null" }

    companion object {
        /** 按点号拆键路径；空段会被跳过。 */
        fun pathOf(key: String): List<String> = key.split('.').map { it.trim() }.filter { it.isNotEmpty() }

        /** 把 SnakeYAML 读出的映射深拷贝为字符串键的 LinkedHashMap（保留文件原有顺序）。 */
        private fun deepMap(source: Map<*, *>): LinkedHashMap<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            for ((key, value) in source) {
                result[key.toString()] = if (value is Map<*, *>) deepMap(value) else value
            }
            return result
        }
    }
}
