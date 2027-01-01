package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import org.bukkit.block.Block
import top.wcpe.mc.plugin.serverprobe.bukkit.paper.PaperChunkAccess
import java.util.function.Predicate

/**
 * 只在 Bukkit 主线程读取已加载区块。世界级快速计数在部分版本只包含正在更新的区块，
 * 直接使用会改变统计范围。Paper 在筛选时计数并拒绝匹配，避免复制容器等方块实体。
 */
internal class TileEntityCounter(
    private val visit: (Chunk, Predicate<Any>) -> Boolean = { chunk, visitor ->
        PaperChunkAccess.visitWithoutSnapshots(chunk, visitor)
    },
) {
    private var useFilter = true

    /** 一次性读取和跨 tick 读取共用同一套过滤与回退语义。 */
    fun count(chunks: Array<out Chunk>): Int = Cursor(chunks).apply {
        advance(Int.MAX_VALUE) { false }
    }.count

    /** 桥接状态原先逐区块容错。过滤器读取异常时只回退该块，读坏一块不丢弃其余区域。 */
    fun countAvailable(chunks: Array<out Chunk>): Int {
        val tally = Tally()
        for (chunk in chunks) {
            val before = tally.count
            if (!visitAvailable(chunk, tally)) {
                tally.count = before + runCatching { chunk.tileEntities.size }.getOrDefault(0)
            }
        }
        return tally.count
    }

    /** 按需查询只读方块类型。每块成功后再合入计数，避免过滤器中途失败导致重复统计。 */
    fun sampleTypes(chunks: Array<out Chunk>, limit: Int): Map<String, Int> {
        val counts = HashMap<String, Int>()
        val names = ArrayList<String>()
        val visitor = Predicate<Any> { block ->
            names.add((block as Block).type.name)
            false
        }
        for (index in 0 until minOf(chunks.size, limit)) {
            val chunk = chunks[index]
            names.clear()
            if (!visitAvailable(chunk, visitor)) {
                names.clear()
                runCatching { chunk.tileEntities }.getOrNull()?.forEach { state ->
                    names.add(runCatching { state.type.name }.getOrDefault("UNKNOWN"))
                }
            }
            for (name in names) counts[name] = (counts[name] ?: 0) + 1
        }
        return counts
    }

    private fun visitAvailable(chunk: Chunk, visitor: Predicate<Any>): Boolean =
        useFilter && runCatching {
            useFilter = tryVisit(chunk, visitor)
            useFilter
        }.getOrDefault(false)

    /** 跨批次只保留这一轮的区块数组，不切片，不加载已卸载的区块。 */
    inner class Cursor(private val chunks: Array<out Chunk>) {
        private var index = 0
        private var resumed = false
        private val tally = Tally()
        val count: Int get() = tally.count
        val complete: Boolean get() = index == chunks.size
        var scanned = 0
            private set

        /** 每个尝试都扣减额度，包括已卸载、过滤失败及重试的区块。 */
        fun advance(limit: Int, expired: () -> Boolean): Int {
            var used = 0
            while (used < limit && !complete && !expired()) {
                val chunk = chunks[index++]
                used++
                if (!resumed || chunk.isLoaded) tallyChunk(chunk)
            }
            resumed = true
            return used
        }

        private fun tallyChunk(chunk: Chunk) {
            if (useFilter && !tryVisit(chunk, tally)) {
                // 首块就不支持此接口时直接用原方法读取当前区块，不浪费整拍。
                useFilter = false
                tally.count = 0
                if (scanned > 0) {
                    // 已有部分结果时整组重读，已花费的区块额度不退还。
                    index = 0
                    scanned = 0
                    return
                }
            }
            if (!useFilter) tally.count += chunk.tileEntities.size
            scanned++
        }
    }

    private fun tryVisit(chunk: Chunk, visitor: Predicate<Any>): Boolean = try {
        visit(chunk, visitor)
    } catch (_: NoSuchMethodError) {
        false
    } catch (_: AbstractMethodError) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

    private class Tally : Predicate<Any> {
        var count = 0

        override fun test(block: Any): Boolean {
            count++
            return false
        }
    }
}
