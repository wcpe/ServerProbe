package top.wcpe.mc.plugin.serverprobe.core.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

class HistoryBatchWriterTest {
    @TempDir
    lateinit var directory: Path

    private val now = System.currentTimeMillis()

    private fun line(index: Int, instance: String = "sample", epoch: Long = now) =
        HistoryLine(directory, instance, epoch, HistoryPrunePolicy(7, 0), "$index\n")

    @Test
    fun `慢写入不占队列锁并且停用前排空所有已接收的行`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<Int>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val appender = HistoryFileAppender()
        val caller = Thread.currentThread()
        val writer = HistoryBatchWriter(capacity = 4, onFailure = { failures.add(it) }) {
            check(Thread.currentThread() !== caller)
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            writes.add(it.size)
            appender.append(it)
        }
        try {
            assertTrue(writer.enqueue(line(1)))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(writer.enqueue(line(2)))
            assertTrue(writer.enqueue(line(3)))
            assertTrue(writer.enqueue(line(4, "other")))
            assertTrue(writer.enqueue(line(5)))
        } finally {
            release.countDown()
            writer.close()
        }
        writer.close()
        assertFalse(writer.enqueue(line(6)))
        assertEquals(emptyList<Throwable>(), failures)
        assertEquals(listOf(1, 2, 1, 1), writes)
        assertEquals(listOf("1", "2", "3", "5"), Files.readAllLines(line(1).path))
        assertEquals(listOf("4"), Files.readAllLines(line(4, "other").path))
    }

    @Test
    fun `满队列关闭唤醒生产者且超时后仍排空已接收行`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val flushed = CountDownLatch(2)
        val failures = CopyOnWriteArrayList<Throwable>()
        val writer = HistoryBatchWriter(capacity = 1, drainTimeoutMs = 50, onFailure = { failures.add(it) }) {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            flushed.countDown()
        }
        try {
            assertTrue(writer.enqueue(line(1)))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(writer.enqueue(line(2)))
            val started = CountDownLatch(1)
            val outcome = CopyOnWriteArrayList<Boolean>()
            val producer = thread(isDaemon = true) {
                started.countDown()
                outcome.add(writer.enqueue(line(3)))
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            writer.close()
            producer.join(5000)
            assertEquals(listOf(false), outcome)
            assertTrue(failures.single() is TimeoutException)
        } finally {
            release.countDown()
        }
        assertTrue(flushed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `跨日按原始时间分桶且单文件失败不终止后续写入`() {
        val yesterday = now - TimeUnit.DAYS.toMillis(1)
        val failures = CopyOnWriteArrayList<Throwable>()
        val appender = HistoryFileAppender()
        val records = listOf(line(1, epoch = yesterday), line(2), line(3, "broken"), line(4))
        HistoryBatchWriter(onFailure = { failures.add(it) }) {
            if (it.first().serverId == "broken") throw IOException("write failed")
            appender.append(it)
        }.use { writer -> records.forEach { assertTrue(writer.enqueue(it)) } }
        assertTrue(failures.single() is IOException)
        assertEquals(listOf("1"), Files.readAllLines(records.first().path))
        assertEquals(listOf("2", "4"), Files.readAllLines(records.last().path))
    }
}
