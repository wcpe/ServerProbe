package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.config.LineSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 停机与状态快照测试（线路治理）。
 *
 * 验证两条容易被忽略的运维性质：
 * - **停机不留线程**：池/发送器停止后不得有残留线程（否则插件热重载会不断累积）；
 * - **状态字段有真源**：`bridge_status` 的计数必须来自真实事件，不能是恒定占位。
 */
class BridgeShutdownAndStatusTest {

    /** 停机后不应残留 `serverprobe-*` 线程。 */
    @Test
    fun `停止后无残留工作线程`() {
        val settings = LineSettings()
        val pools = BridgePools(settings)
        val sender = FrameSender(settings, null)
        val sending = Thread(sender::runLoop).apply { isDaemon = true }
        val worker: Thread
        try {
            sending.start()
            worker = workerOf(pools, ExecutorKind.COMMAND)
            assertTrue(worker.isAlive)
        } finally {
            sender.shutdown()
            pools.shutdownNow()
        }
        assertTrue(pools.awaitTermination(3_000), "停机后所有池都应终止")
        for (thread in listOf(worker, sending)) {
            thread.join(3_000)
            assertFalse(thread.isAlive, "停机后仍在运行的线程 ${thread.name}")
        }
    }

    /** 状态快照的计数来自真实事件。 */
    @Test
    fun `状态计数字段有真源`() {
        val settings = LineSettings(bestEffortCapacity = 1, reliableCapacity = 1, spillEnabled = false)
        val sender = FrameSender(settings, null)
        val pools = BridgePools(settings)
        val kernel = BridgeKernel(sender, pools, parse = { null }, encodeReceipt = { _, _ -> null })

        try {
            // 制造一次可丢丢弃 + 一次可靠拒绝
            repeat(3) { sender.submit(bestEffort(0)) }
            repeat(3) { sender.submit(reliable(0)) }
            // 制造一次解析失败
            kernel.onFrame("bad")
            // 制造一次入站超限
            kernel.onInboundTooLarge(payloadSkipped = true)

            val send = sender.status()
            val core = kernel.status()

            assertTrue(send.bestEffortDropped > 0, "可丢丢弃计数应 > 0,实际=${send.bestEffortDropped}")
            assertTrue(send.reliableRejected > 0, "可靠拒绝计数应 > 0,实际=${send.reliableRejected}")
            assertEquals(1, core.inboundFrames, "入站帧计数应来自真实帧")
            assertTrue(core.parseErrors > 0, "解析失败计数应 > 0")
            assertEquals(1, core.tooLarge, "超限计数应来自真实调用")
            assertEquals(0, send.commandResultRejected, "未发生回执拒绝时应为 0")
        } finally {
            sender.shutdown()
            pools.shutdownNow()
        }
    }

    /** 三个池的线程名前缀互不重叠(隔离可被观测)。 */
    @Test
    fun `三池线程名可区分`() {
        val settings = LineSettings(cmdPoolSize = 1, eventPoolSize = 1, reloadPoolSize = 1)
        val pools = BridgePools(settings)
        try {
            val workers = mapOf(
                ExecutorKind.COMMAND to BridgePools.THREAD_CMD,
                ExecutorKind.EVENT to BridgePools.THREAD_EVENT,
                ExecutorKind.RELOAD to BridgePools.THREAD_RELOAD,
            ).map { (kind, prefix) ->
                workerOf(pools, kind).also { assertTrue(it.name.startsWith(prefix), it.name) }
            }
            assertEquals(3, workers.toSet().size)
        } finally {
            pools.shutdownNow()
        }
    }

    private fun bestEffort(index: Int) = OutboundFrame(
        type = OutboundFrame.TYPE_EVENT,
        event = "demo_change",
        domain = "demo",
        payload = "e-$index",
        priority = OutboundFrame.Priority.BEST_EFFORT_EVENT,
    )

    private fun reliable(index: Int) = OutboundFrame(
        type = OutboundFrame.TYPE_EVENT,
        event = "demo_change",
        domain = "demo",
        payload = "r-$index",
        priority = OutboundFrame.Priority.RELIABLE_EVENT,
    )

    /** 只收集本次投递实际使用的线程，避免其他测试创建的同名线程污染判断。 */
    private fun workerOf(pools: BridgePools, kind: ExecutorKind): Thread {
        val worker = CompletableFuture<Thread>()
        assertTrue(pools.submit(kind) { worker.complete(Thread.currentThread()) })
        return worker.get(5, TimeUnit.SECONDS)
    }
}
