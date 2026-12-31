package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.Chunk
import top.wcpe.mc.plugin.serverprobe.bukkit.paper.PaperChunkAccess
import java.util.function.Predicate

/**
 * 只在 Bukkit 主线程读取已经加载的区块。世界级快速计数在部分版本只包含正在更新的区块，
 * 直接使用会改变统计范围。Paper 可先对候选方块计数并拒绝匹配，避免复制容器等方块实体。
 */
internal class TileEntityCounter(
    private val visit: (Chunk, Predicate<Any>) -> Boolean = { chunk, visitor ->
        PaperChunkAccess.visitWithoutSnapshots(chunk, visitor)
    },
) {
    private var useFilter = true

    /** 不支持过滤时只探测一次。中途回退要重新统计整组，不能重复加上已访问的部分。 */
    fun count(chunks: Array<out Chunk>): Int {
        if (useFilter && chunks.isNotEmpty()) {
            val tally = Tally()
            useFilter = try {
                chunks.all { visit(it, tally) }
            } catch (_: NoSuchMethodError) {
                false
            } catch (_: AbstractMethodError) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (useFilter) return tally.count
        }
        return chunks.sumOf { it.tileEntities.size }
    }

    private class Tally : Predicate<Any> {
        var count = 0
            private set

        override fun test(block: Any): Boolean {
            count++
            return false
        }
    }
}
