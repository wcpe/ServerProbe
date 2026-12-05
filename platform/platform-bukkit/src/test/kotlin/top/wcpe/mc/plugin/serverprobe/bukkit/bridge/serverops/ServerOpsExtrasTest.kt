package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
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
    @DisplayName("Paper 版本与构建号决定 tick 样本布局")
    fun detectsTickTimesLayoutByPaperVersionAndBuild() {
        assertEquals(
            ServerOpsExtras.TickTimesLayout.RING,
            ServerOpsExtras.tickTimesLayout("1.21.8-R0.1-SNAPSHOT", "1.21.8-100-abc (MC: 1.21.8)"),
        )
        assertEquals(
            ServerOpsExtras.TickTimesLayout.RING,
            ServerOpsExtras.tickTimesLayout("1.21.9-R0.1-SNAPSHOT", "1.21.9-47-abc (MC: 1.21.9)"),
        )
        assertEquals(
            ServerOpsExtras.TickTimesLayout.DURATION_SORTED,
            ServerOpsExtras.tickTimesLayout("1.21.9-R0.1-SNAPSHOT", "1.21.9-48-abc (MC: 1.21.9)"),
        )
        assertEquals(
            ServerOpsExtras.TickTimesLayout.CHRONOLOGICAL,
            ServerOpsExtras.tickTimesLayout("1.21.10-R0.1-SNAPSHOT", "1.21.10-1-abc (MC: 1.21.10)"),
        )
        assertEquals(
            ServerOpsExtras.TickTimesLayout.UNKNOWN,
            ServerOpsExtras.tickTimesLayout("1.21.9-R0.1-SNAPSHOT", "custom-unknown"),
        )
    }
}
