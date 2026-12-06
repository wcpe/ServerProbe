package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure

/**
 * 保留注释、顺序与缩进的块状 YAML 文本编辑器。
 *
 * ## 为什么不直接用 `YamlConfiguration` 读改写
 *
 * 改一个键就整份重写，`spigot.yml` / `paper-global.yml` 里那些解释性注释会全部丢失——
 * 而注释正是运维在服务器上判断「这行为什么这么配」的唯一依据。这里只改动命中的那一行，
 * 其余字节原样保留。
 *
 * ## 能力边界（够用且诚实）
 *
 * - 只支持**块状映射**（`key: value` 与缩进嵌套），不处理锚点/别名/多行块标量；
 * - 值为内联字符串/数字/布尔/内联列表时原样展示，子块不展开为叶子（由递归入口决定）；
 * - 找不到父级时按键路径自动补齐父块（只补映射层，不补列表）。
 */
@Suppress("LoopWithTooManyJumpStatements", "TooManyFunctions")
// 行扫描器是围绕同一份行缓冲的紧凑状态机；拆出多个类型只会把索引与缩进不变量分散得更难审。
internal class YamlTextEditor(text: String) {

    private val lines: MutableList<String> = text.split("\n").toMutableList()

    /** 一条叶子配置。 */
    data class Entry(val path: String, val value: String, val kind: String)

    /** 展开为叶子条目（最多 [limit] 条）。 */
    fun entries(limit: Int): List<Entry> {
        val result = ArrayList<Entry>()
        val stack = ArrayList<Pair<Int, String>>()
        var index = 0
        while (index < lines.size && result.size < limit) {
            collect(index, stack)?.let(result::add)
            index++
        }
        return result
    }

    /** 尝试把第 [index] 行归入叶子或层级栈；不是叶子时返回 null。 */
    private fun collect(index: Int, stack: MutableList<Pair<Int, String>>): Entry? {
        val line = lines[index]
        if (ignorable(line) || isListItem(line)) return null
        val split = splitKey(line) ?: return null
        val indent = indentOf(line)
        while (stack.isNotEmpty() && stack[stack.size - 1].first >= indent) stack.removeAt(stack.size - 1)
        val path = (stack.map { it.second } + split.first).joinToString(".")
        val next = nextMeaningful(index + 1)
        val nestedMap = next != null && indentOf(lines[next]) > indent && !isListItem(lines[next])
        if (nestedMap) {
            stack.add(indent to split.first)
            return null
        }
        val blockList = next != null && isListItem(lines[next]) && indentOf(lines[next]) >= indent
        val raw = if (blockList && next != null) collectList(next) else split.second
        return Entry(path, raw, kindOf(raw, blockList))
    }

    /** 写入一个叶子；返回 true 表示新建（原本不存在）。 */
    fun set(path: List<String>, rawValue: String): Boolean {
        requirePath(path)
        val existing = find(path)
        if (existing >= 0) {
            ensureLeaf(existing, path)
            val line = lines[existing]
            val colon = line.indexOf(':')
            val head = line.substring(0, colon + 1)
            val comment = inlineComment(line.substring(colon + 1))
            lines[existing] = "$head $rawValue$comment"
            return false
        }
        insert(path, rawValue)
        return true
    }

    /** 删除一个叶子（连同它的子块）；返回是否真的删掉了。 */
    fun remove(path: List<String>): Boolean {
        requirePath(path)
        var index = find(path)
        if (index < 0) return false
        val indent = indentOf(lines[index])
        lines.removeAt(index)
        while (index < lines.size) {
            val line = lines[index]
            if (line.isBlank() || line.trimStart().startsWith("#")) {
                if (!continuesDeletedBlock(lines, index, indent)) break
                val outerComment = line.trimStart().startsWith("#") && indentOf(line) <= indent
                if (outerComment) index++ else lines.removeAt(index)
                continue
            }
            val lineIndent = indentOf(line)
            if (lineIndent > indent || (lineIndent == indent && isListItem(line))) lines.removeAt(index) else break
        }
        pruneEmptyParents(path)
        return true
    }

    /** 删除叶子后自内向外清掉只剩空壳的父级块，避免“删除成功但配置仍保留空分组”。 */
    private fun pruneEmptyParents(path: List<String>) {
        for (size in path.size - 1 downTo 1) {
            val index = find(path.subList(0, size))
            if (index < 0) return
            val indent = indentOf(lines[index])
            val next = nextMeaningful(index + 1)
            if (next != null && !leavesBlock(lines[next], indent)) return
            lines.removeAt(index)
        }
    }

    /** 渲染回文本（保留原文件的行尾风格：末尾无换行时不补）。 */
    fun render(): String = lines.joinToString("\n")

    // ---------- 内部 ----------

    private fun insert(path: List<String>, rawValue: String) {
        val parentPath = path.dropLast(1)
        val key = path.last()
        val anchor: Int
        val indent: Int
        if (parentPath.isEmpty()) {
            anchor = lastMeaningful()
            indent = 0
        } else {
            val found = find(parentPath)
            val parent = if (found >= 0) found else createParents(parentPath)
            ensureExpandableParent(parent, parentPath)
            anchor = lastLineOfBlock(parent)
            indent = childIndentOf(parent) ?: (indentOf(lines[parent]) + 2)
        }
        val line = " ".repeat(indent) + key + ":" + if (rawValue.isBlank()) "" else " $rawValue"
        if (anchor < 0) lines.add(0, line) else lines.add(anchor + 1, line)
    }

    /** 自根向下补齐缺失的父级块，返回最内层父级的行下标。 */
    private fun createParents(path: List<String>): Int {
        var prefixSize = path.size
        var parentIndex = -1
        while (prefixSize > 0 && parentIndex < 0) {
            parentIndex = find(path.subList(0, prefixSize))
            if (parentIndex < 0) prefixSize--
        }
        if (parentIndex >= 0) ensureExpandableParent(parentIndex, path.subList(0, prefixSize))
        var indent = if (parentIndex >= 0) childIndentOf(parentIndex) ?: (indentOf(lines[parentIndex]) + 2) else 0
        var anchor = if (parentIndex >= 0) lastLineOfBlock(parentIndex) else lastMeaningful()
        for (index in prefixSize until path.size) {
            val line = " ".repeat(indent) + path[index] + ":"
            val position = if (anchor < 0) 0 else anchor + 1
            lines.add(position, line)
            anchor = position
            indent += 2
        }
        return anchor
    }

    private fun ensureLeaf(index: Int, path: List<String>) {
        val next = nextMeaningful(index + 1)
        if (next != null && (indentOf(lines[next]) > indentOf(lines[index]) || isListItem(lines[next]))) {
            throw ServerOpsFailure.invalid("${path.joinToString(".")} 是一个分组或列表，不能用标量覆盖")
        }
    }

    /** 允许在显式空映射下补子项；标量或非空内联集合不能安全改写为块映射。 */
    private fun ensureExpandableParent(index: Int, path: List<String>) {
        val line = lines[index]
        val colon = line.indexOf(':')
        if (colon < 0) return
        val next = nextMeaningful(index + 1)
        if (next != null && isListItem(lines[next]) && indentOf(lines[next]) >= indentOf(line)) {
            throw ServerOpsFailure.invalid("${path.joinToString(".")} 是一个列表，不能追加映射子键")
        }
        val value = stripInlineComment(line.substring(colon + 1))
        when {
            value == "{}" -> lines[index] = line.substring(0, colon + 1) + inlineComment(line.substring(colon + 1))
            value.isNotEmpty() -> throw ServerOpsFailure.invalid("${path.joinToString(".")} 不是块映射，不能追加子键")
        }
    }

    private fun find(path: List<String>): Int {
        var parentIndex = -1
        var parentIndent = -1
        var start = 0
        var end = lines.size
        for (segment in path) {
            val childIndent = firstChildIndent(start, end, parentIndent)
            var found = -1
            var index = start
            while (index < end) {
                val line = lines[index]
                if (ignorable(line)) {
                    index++
                    continue
                }
                val indent = indentOf(line)
                if (indent <= parentIndent) break
                val split = if (isListItem(line)) null else splitKey(line)
                if (split != null && indent == childIndent && split.first == segment) {
                    found = index
                    break
                }
                index++
            }
            if (found < 0) return -1
            parentIndex = found
            parentIndent = indentOf(lines[found])
            start = found + 1
            end = blockEnd(found)
        }
        return parentIndex
    }

    private fun firstChildIndent(start: Int, end: Int, parentIndent: Int): Int {
        var result = Int.MAX_VALUE
        for (index in start until end) {
            val line = lines[index]
            if (ignorable(line)) continue
            val indent = indentOf(line)
            if (indent <= parentIndent) break
            if (indent < result) result = indent
        }
        return if (result == Int.MAX_VALUE) parentIndent + 2 else result
    }

    private fun blockEnd(index: Int): Int {
        val indent = indentOf(lines[index])
        var cursor = index + 1
        while (cursor < lines.size) {
            val line = lines[cursor]
            if (!ignorable(line) && leavesBlock(line, indent)) return cursor
            cursor++
        }
        return lines.size
    }

    private fun leavesBlock(line: String, indent: Int): Boolean {
        val lineIndent = indentOf(line)
        return lineIndent <= indent && !(lineIndent == indent && isListItem(line))
    }

    private fun lastLineOfBlock(index: Int): Int {
        var last = index
        var cursor = index + 1
        val indent = indentOf(lines[index])
        while (cursor < lines.size) {
            val line = lines[cursor]
            if (line.isBlank()) {
                cursor++
                continue
            }
            if (indentOf(line) <= indent && !(indentOf(line) == indent && isListItem(line))) break
            last = cursor
            cursor++
        }
        return last
    }

    private fun childIndentOf(index: Int): Int? {
        val end = blockEnd(index)
        val indent = indentOf(lines[index])
        for (cursor in index + 1 until end) {
            val line = lines[cursor]
            if (!ignorable(line) && indentOf(line) > indent) return indentOf(line)
        }
        return null
    }

    private fun collectList(start: Int): String {
        val indent = indentOf(lines[start])
        val items = ArrayList<String>()
        var cursor = start
        while (cursor < lines.size) {
            val line = lines[cursor]
            if (line.isBlank()) {
                cursor++
                continue
            }
            if (line.trimStart().startsWith("#")) {
                cursor++
                continue
            }
            val lineIndent = indentOf(line)
            if (lineIndent < indent || (lineIndent == indent && !isListItem(line))) break
            if (lineIndent == indent) items.add(line.trim().removePrefix("-").trim())
            cursor++
        }
        return items.joinToString(", ", "[", "]")
    }

    private fun lastMeaningful(): Int {
        var index = lines.size - 1
        while (index >= 0) {
            if (!ignorable(lines[index])) return index
            index--
        }
        return -1
    }

    private fun nextMeaningful(start: Int): Int? {
        var index = start
        while (index < lines.size) {
            if (!ignorable(lines[index])) return index
            index++
        }
        return null
    }

    private fun requirePath(path: List<String>) {
        if (path.isEmpty() || path.any { it.isBlank() }) throw ServerOpsFailure.invalid("配置键不能为空")
        path.forEach { key ->
            if (key.contains(':') || key.contains('#')) {
                throw ServerOpsFailure.invalid("配置键不能包含冒号或井号：$key")
            }
        }
    }

    companion object {
        /** 按点号拆键路径；空段会被跳过。 */
        fun pathOf(key: String): List<String> = key.split('.').map { it.trim() }.filter { it.isNotEmpty() }

        private fun ignorable(line: String): Boolean {
            val trimmed = line.trim()
            return trimmed.isEmpty() || trimmed.startsWith("#") || trimmed == "---"
        }

        private fun isListItem(line: String): Boolean = line.trim().startsWith("- ")

        private fun indentOf(line: String): Int = line.length - line.trimStart(' ').length

        /** 取行内注释（含它前面的空白），保留原作者的对齐习惯。 */
        private fun inlineComment(value: String): String {
            var quote: Char? = null
            var index = 0
            while (index < value.length) {
                val ch = value[index]
                when {
                    quote != null -> if (ch == quote) quote = null
                    ch == '\'' || ch == '"' -> quote = ch
                    ch == '#' && (index == 0 || value[index - 1] == ' ' || value[index - 1] == '\t') -> {
                        var start = index
                        while (start > 0 && (value[start - 1] == ' ' || value[start - 1] == '\t')) start--
                        return value.substring(start)
                    }
                }
                index++
            }
            return ""
        }

        /** 拆出 `key: value`；列表项或无冒号行返回 null。 */
        private fun splitKey(line: String): Pair<String, String>? {
            val colon = line.indexOf(':')
            if (colon < 0) return null
            val key = line.substring(0, colon).trim().removeSurrounding("\"").removeSurrounding("'")
            if (key.isEmpty()) return null
            return key to stripInlineComment(line.substring(colon + 1))
        }

        /** 去掉行内注释；引号内部的 `#` 不算注释。 */
        private fun stripInlineComment(value: String): String {
            var quote: Char? = null
            var index = 0
            while (index < value.length) {
                val ch = value[index]
                when {
                    quote != null -> if (ch == quote) quote = null
                    ch == '\'' || ch == '\"' -> quote = ch
                    ch == '#' && (index == 0 || value[index - 1] == ' ' || value[index - 1] == '\t') ->
                        return value.substring(0, index).trim()
                }
                index++
            }
            return value.trim()
        }

        private fun kindOf(value: String, isList: Boolean): String = when {
            isList || value.startsWith("[") -> "list"
            value.startsWith("{") -> "map"
            value.equals("true", true) || value.equals("false", true) -> "boolean"
            value.toLongOrNull() != null || value.toDoubleOrNull() != null -> "number"
            value.isEmpty() -> "empty"
            else -> "string"
        }
    }
}

private fun continuesDeletedBlock(lines: List<String>, start: Int, indent: Int): Boolean {
    var cursor = start
    while (cursor < lines.size) {
        val line = lines[cursor]
        if (line.isBlank() || line.trimStart().startsWith("#")) {
            cursor++
            continue
        }
        val lineIndent = line.length - line.trimStart(' ').length
        return lineIndent > indent || (lineIndent == indent && line.trim().startsWith("- "))
    }
    return false
}
