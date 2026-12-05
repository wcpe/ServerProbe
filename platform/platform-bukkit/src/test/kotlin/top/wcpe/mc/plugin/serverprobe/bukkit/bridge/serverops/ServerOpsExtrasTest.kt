package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** [ServerOpsExtras] 的纯函数边界。 */
class ServerOpsExtrasTest {

    @Test
    @DisplayName("回绕的 tick 环形缓冲区恢复时间顺序")
    fun reordersWrappedTickRingBuffer() {
        val raw = (1L..100L).toList().toLongArray()

        val ordered = ServerOpsExtras.chronologicalTickTimes(raw, currentTick = 104)

        assertArrayEquals((5L..100L).toList().toLongArray() + (1L..4L).toList().toLongArray(), ordered)
        assertArrayEquals(longArrayOf(100L, 1L, 2L, 3L, 4L), ordered.takeLast(5).toLongArray())
    }

    @Test
    @DisplayName("Paper 版本决定是否按时间有序返回 tick 样本")
    fun detectsChronologicalTickTimesByPaperVersion() {
        assertFalse(ServerOpsExtras.usesOrderedTickTimes("1.21.4-R0.1-SNAPSHOT"))
        assertFalse(ServerOpsExtras.usesOrderedTickTimes("1.21.8-R0.1-SNAPSHOT"))
        assertTrue(ServerOpsExtras.usesOrderedTickTimes("1.21.9-R0.1-SNAPSHOT"))
        assertTrue(ServerOpsExtras.usesOrderedTickTimes("1.21.11-R0.1-SNAPSHOT"))
    }
}
