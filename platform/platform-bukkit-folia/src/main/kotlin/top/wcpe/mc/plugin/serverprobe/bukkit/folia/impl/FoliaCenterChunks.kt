package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.ThreadedRegionizer
import java.lang.invoke.MethodHandles
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * 在 computeForAllRegions 的读锁内只复制非空位图字及对应原点。分区拓扑由锁保护，
 * 非空 section 内的区块仍可并发增减，因此每个字只读一次，不依赖异步刷新的 chunkCount。
 * 不持有内核数组或 section，不在读锁内展开、排序或调用重新加锁的 getOwnedChunks()。
 */
internal class FoliaCenterChunks {
    private var words = LongArray(INITIAL_SIZE)
    private var used = 0
    private var keys = LongArray(INITIAL_SIZE)

    fun reset() {
        used = 0
    }

    /** 只保留常规负载所需的内存，异常大的世界本轮采完即释放。 */
    fun reusable(): Boolean = words.size <= RETAINED_SIZE && keys.size <= RETAINED_SIZE

    fun shiftOf(regioniser: ThreadedRegionizer<*, *>): Int = sectionLayout?.shift?.getInt(regioniser) ?: -1

    fun snapshot(region: ThreadedRegionizer.ThreadedRegion<*, *>, shift: Int): Center? {
        val layout = sectionLayout ?: return null
        val sections = layout.sections.get(region) as? Map<*, *> ?: return null
        val start = used
        for (section in sections.values) {
            if (!layout.x.declaringClass.isInstance(section)) return null
            val bits = layout.bits.get(section) as? LongArray ?: return null
            if (!append(layout.x.getInt(section), layout.z.getInt(section), shift, bits)) return null
        }
        return centerSince(start, shift)
    }

    /** 一个字覆盖的局部坐标由 Folia 的 (x | (z << shift)) 位索引确定。 */
    fun append(sectionX: Int, sectionZ: Int, shift: Int, bits: LongArray): Boolean {
        if (shift !in 0..MAX_SHIFT || bits.size != maxOf(1, (1 shl (shift * 2)) / Long.SIZE_BITS)) return false
        val mask = (1 shl shift) - 1
        for (index in bits.indices) {
            val word = WORD.getOpaque(bits, index) as Long
            if (word == 0L) continue
            val base = index * Long.SIZE_BITS
            val x = (sectionX shl shift) or (base and mask)
            val z = (sectionZ shl shift) or (base ushr shift)
            if (used == words.size) words = words.copyOf(used * 2)
            words[used++] = (z.toLong() shl 32) or (x.toLong() and LOW_BITS)
            words[used++] = word
        }
        return true
    }

    fun centerSince(start: Int, shift: Int): Center = Center(start, used, shift)

    /** 每个区域只持有本轮区间；其他区域扩容后仍从当前数组读取。 */
    inner class Center(private val start: Int, private val end: Int, private val shift: Int) {
        fun coordinates(): Pair<Int, Int>? {
            val mask = (1 shl shift) - 1
            var count = 0
            for (index in start until end step 2) {
                val origin = words[index]
                var bits = words[index + 1]
                while (bits != 0L) {
                    val bit = bits.countTrailingZeroBits()
                    bits = bits and (bits - 1)
                    val x = origin.toInt() or (bit and mask)
                    val z = (origin shr 32).toInt() or (bit ushr shift)
                    if (count == keys.size) keys = keys.copyOf(count * 2)
                    // 高位保留有符号 z，低位翻转 x 的符号位，使有符号 long 排序等价于先 z 后 x。
                    keys[count++] = (z.toLong() shl 32) or ((x xor Int.MIN_VALUE).toLong() and LOW_BITS)
                }
            }
            if (count == 0) return null
            val middle = selectMiddle(count)
            return (middle.toInt() xor Int.MIN_VALUE) to (middle shr 32).toInt()
        }
    }

    /**
     * 只定位上中位数。JDK 的原始数组排序也可能为已有序段分配归并缓冲。
     * 以中间元素分区，限制退化输入的迭代次数；兜底只排尚未确定的区间。
     */
    private fun selectMiddle(count: Int): Long {
        val target = count ushr 1
        var left = 0
        var right = count - 1
        var budget = 2 * (Int.SIZE_BITS - count.countLeadingZeroBits())
        while (left < right && budget-- > 0) {
            val pivot = keys[(left + right) ushr 1]
            var i = left
            var j = right
            while (i <= j) {
                while (keys[i] < pivot) i++
                while (keys[j] > pivot) j--
                if (i <= j) {
                    val value = keys[i]
                    keys[i++] = keys[j]
                    keys[j--] = value
                }
            }
            when {
                target <= j -> right = j
                target >= i -> left = i
                else -> return keys[target]
            }
        }
        if (left < right) keys.sort(left, right + 1)
        return keys[target]
    }

    private class SectionLayout(val sections: Field, val bits: Field, val x: Field, val z: Field, val shift: Field)

    companion object {
        private const val INITIAL_SIZE = 256
        private const val RETAINED_SIZE = 32768
        private const val MAX_SHIFT = 8
        private const val LOW_BITS = 0xffff_ffffL
        private val WORD = MethodHandles.arrayElementVarHandle(LongArray::class.java)

        /** 只接受已知布局，其他内核仍走锁外原生中心。首次解析在枚举前完成。 */
        private val sectionLayout = try {
            val region = ThreadedRegionizer.ThreadedRegion::class.java
            val section = ThreadedRegionizer.ThreadedRegionSection::class.java
            SectionLayout(
                region.member("sectionByKey", Map::class.java),
                section.member("chunksBitset", LongArray::class.java),
                section.member("sectionX", Integer.TYPE),
                section.member("sectionZ", Integer.TYPE),
                ThreadedRegionizer::class.java.member("sectionChunkShift", Integer.TYPE),
            )
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: SecurityException) {
            null
        }

        private fun Class<*>.member(name: String, expected: Class<*>): Field = getDeclaredField(name).also {
            if (Modifier.isStatic(it.modifiers) || !expected.isAssignableFrom(it.type) || !it.trySetAccessible()) {
                throw NoSuchFieldException(name)
            }
        }
    }
}
