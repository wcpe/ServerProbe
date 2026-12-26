package top.wcpe.mc.plugin.serverprobe.bukkit.startup

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock

/** 验证启动入口的防重和快照顺序。派发时只记录调度，避免执行依赖平台和存储的异步任务。 */
@ResourceLock("StartupLoadListener")
class StartupProfileFallbackContractTest {
    private val listener = StartupLoadListener
    private lateinit var originalInputs: () -> Triple<Long, List<String>, String>
    private lateinit var originalDispatch: (() -> Unit) -> Unit
    private var snapshots = 0
    private val snapshotsAtDispatch = mutableListOf<Int>()

    @BeforeEach
    fun install() {
        originalInputs = listener.snapshotInputs
        originalDispatch = listener.dispatchAssembly
        listener.resetAssemblyTriggeredForTest()
        listener.snapshotInputs = {
            snapshots++
            Triple(1000L, listOf("world"), "1.20.1")
        }
        listener.dispatchAssembly = { snapshotsAtDispatch.add(snapshots) }
    }

    @AfterEach
    fun restore() {
        listener.snapshotInputs = originalInputs
        listener.dispatchAssembly = originalDispatch
        listener.resetAssemblyTriggeredForTest()
    }

    private fun assertSingleAssembly() {
        assertEquals(1, snapshots, "仅在首次启动事件采集快照")
        assertEquals(listOf(1), snapshotsAtDispatch, "快照必须先于异步任务派发且仅派发一次")
    }

    @Test
    @DisplayName("事件路径触发一次装配")
    fun `事件路径触发一次`() {
        listener.onServerLoadEvent(startup = true)
        assertSingleAssembly()
    }

    @Test
    fun `RELOAD 不采集快照也不派发装配`() {
        listener.onServerLoadEvent(startup = false)
        assertEquals(0, snapshots)
        assertEquals(emptyList<Int>(), snapshotsAtDispatch)
    }

    @Test
    fun `事件路径触发后 ACTIVE 兜底不会重复装配`() {
        listener.onServerLoadEvent(startup = true)
        listener.onActiveFallback()
        assertSingleAssembly()
    }

    @Test
    fun `重复事件不重复装配`() {
        repeat(3) { listener.onServerLoadEvent(startup = true) }
        assertSingleAssembly()
    }

    @Test
    fun `RELOAD 不消耗后续启动事件的装配机会`() {
        listener.onServerLoadEvent(startup = false)
        listener.onServerLoadEvent(startup = true)
        assertSingleAssembly()
    }
}
