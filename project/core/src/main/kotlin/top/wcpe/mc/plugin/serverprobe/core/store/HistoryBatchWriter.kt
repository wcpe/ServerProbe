package top.wcpe.mc.plugin.serverprobe.core.store

import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 只供异步采集任务投递。单写方按到达顺序一次取完积压，正常无积压时立即落盘。
 * 队列和正在写的批次各至多 [capacity] 行。持续饱和时由采集任务背压，游戏线程不承接写入。
 * 只有最终停用才等待已接收的批次，等待有上限，文件操作始终在锁外的后台线程执行。
 */
internal class HistoryBatchWriter(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val drainTimeoutMs: Long = DEFAULT_DRAIN_TIMEOUT_MS,
    private val onFailure: (Throwable) -> Unit,
    private val write: (List<HistoryLine>) -> Unit,
) : Closeable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pending = ArrayDeque<HistoryLine>()
    private var closed = false
    private var worker: Thread? = null

    init {
        require(capacity > 0 && drainTimeoutMs > 0)
    }

    fun enqueue(line: HistoryLine): Boolean = lock.withLock {
        while (!closed && pending.size >= capacity) {
            changed.awaitUninterruptibly()
        }
        if (closed) return false
        if (worker == null) {
            worker = Thread(::drain, "ServerProbe-history").apply {
                isDaemon = true
                start()
            }
        }
        pending.addLast(line)
        changed.signalAll()
        true
    }

    private fun takeBatch(): List<HistoryLine> = lock.withLock {
        while (pending.isEmpty() && !closed) {
            changed.awaitUninterruptibly()
        }
        val batch = pending.toList()
        pending.clear()
        changed.signalAll()
        batch
    }

    private fun drain() {
        while (true) {
            val batch = takeBatch()
            if (batch.isEmpty()) return
            // 跨天或实例变更时分开写，单个文件失败不妨碍批中其余目标。
            var start = 0
            while (start < batch.size) {
                var end = start + 1
                while (end < batch.size && batch[end].path == batch[start].path) end++
                runCatching { write(batch.subList(start, end)) }.onFailure(onFailure)
                start = end
            }
        }
    }

    override fun close() {
        val thread = lock.withLock {
            if (closed) return
            closed = true
            changed.signalAll()
            worker
        } ?: return
        if (thread === Thread.currentThread()) return
        try {
            thread.join(drainTimeoutMs)
            if (thread.isAlive) onFailure(TimeoutException("等待历史指标排空超时，后台继续写入"))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            onFailure(interrupted)
        }
    }

    private companion object {
        const val DEFAULT_CAPACITY = 8
        val DEFAULT_DRAIN_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(3)
    }
}
