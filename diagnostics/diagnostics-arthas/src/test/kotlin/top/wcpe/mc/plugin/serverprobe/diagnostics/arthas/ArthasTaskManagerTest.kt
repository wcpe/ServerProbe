package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasCommandRequest
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasTaskState
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ArthasTaskManagerTest {

    @Test
    fun `JFR 失败文本不能仅凭 Shell 正常返回判为成功`() {
        val tasks = ArthasTaskManager(
            ArthasCommandRunner { _, output -> output.append("Could not start recording, not able to read settings") },
            executor = InlineExecutorService(),
        )
        try {
            val rejected = tasks.submit(ArthasCommandRequest("jfr start -s broken", 0))
            assertEquals(ArthasTaskState.FAILED, tasks.status(rejected.taskId).state)
            assertTrue(tasks.output(rejected.taskId, 0).content.contains("read settings"))
            val ordinary = tasks.submit(ArthasCommandRequest("help", 0))
            assertEquals(ArthasTaskState.SUCCEEDED, tasks.status(ordinary.taskId).state)
        } finally {
            tasks.close()
        }
    }


    @Test
    fun `任务输出受限且完成状态可查询`() {
        val tasks = ArthasTaskManager(
            ArthasCommandRunner { _, output -> output.append("x".repeat(32)) },
            maxOutputChars = 16,
            executor = InlineExecutorService(),
        )
        try {
            val task = tasks.submit(ArthasCommandRequest("sc *", 0))

            val result = tasks.output(task.taskId, 0)
            assertEquals(ArthasTaskState.SUCCEEDED, tasks.status(task.taskId).state)
            assertTrue(result.truncated)
        } finally {
            tasks.close()
        }
    }

    @Test
    fun `取消任务会中断执行器并记录取消状态`() {
        val started = CountDownLatch(1)
        val tasks = ArthasTaskManager(ArthasCommandRunner { _, _ ->
            started.countDown()
            CountDownLatch(1).await()
        })
        try {
            val task = tasks.submit(ArthasCommandRequest("trace A m", 5_000))
            assertTrue(started.await(1, TimeUnit.SECONDS))

            assertEquals(ArthasTaskState.CANCELLED, tasks.cancel(task.taskId).state)
        } finally {
            tasks.close()
        }
    }

    @Test
    fun `超时中断后保留超时状态而非误标为取消`() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val executor = worker.awaitStart(started)
        val runner = ArthasCommandRunner { _, _ ->
            started.countDown()
            try {
                CountDownLatch(1).await()
            } catch (error: InterruptedException) {
                interrupted.countDown()
                throw error
            }
        }
        ArthasTaskManager(runner, executor = executor).use { tasks ->
            val task = tasks.submit(ArthasCommandRequest("watch A m", 20))
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
            // 同一执行器上的下一项完成时，原运行器已经退出并尝试写回终态。
            worker.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(ArthasTaskState.TIMED_OUT, tasks.status(task.taskId).state)
        }
    }

    @Test
    fun `完成任务超过保留期后自动清理`() {
        val tasks = ArthasTaskManager(
            ArthasCommandRunner { _, _ -> },
            executor = InlineExecutorService(),
        )
        try {
            val task = tasks.submit(ArthasCommandRequest("sc *", 0))
            tasks.cleanupCompleted()
            assertEquals(ArthasTaskState.SUCCEEDED, tasks.status(task.taskId).state)
            tasks.expireCompleted()

            assertEquals(ArthasTaskState.FAILED, tasks.status(task.taskId).state)
        } finally {
            tasks.close()
        }
    }

    @Test
    fun `反射失败状态保留目标异常类型而不泄露命令`() {
        val tasks = ArthasTaskManager(
            ArthasCommandRunner { _, _ ->
                throw InvocationTargetException(IllegalArgumentException("不应暴露的命令参数"))
            },
            executor = InlineExecutorService(),
        )
        try {
            val task = tasks.submit(ArthasCommandRequest("watch 私密参数", 0))

            val result = tasks.status(task.taskId)
            assertEquals(ArthasTaskState.FAILED, result.state)
            assertTrue(result.message.contains("IllegalArgumentException"))
            assertTrue(result.message.contains("私密参数").not())
        } finally {
            tasks.close()
        }
    }

    @Test
    fun `关闭任务管理器会关闭可关闭的命令运行器`() {
        val runner = CloseableRunner()
        ArthasTaskManager(runner).close()

        assertTrue(runner.closed)
    }

    @Test
    fun `成功和失败终态不能被重复取消改写且只审计一次`() {
        val records = mutableListOf<ArthasAuditRecord>()
        val runner = ArthasCommandRunner { command, _ -> check(command == "成功") }
        ArthasTaskManager(runner, audit = { records.add(it) }, executor = InlineExecutorService()).use { tasks ->
            for (command in listOf("成功", "失败")) {
                val id = tasks.submit(ArthasCommandRequest(command, 1000)).taskId
                val before = tasks.status(id)
                repeat(2) { assertEquals(before, tasks.cancel(id)) }
                assertEquals(before, tasks.status(id))
                assertEquals(before.state, records.single { it.taskId == id }.state)
            }
        }
    }

    @Test
    fun `排队取消和超时均立即释放队列并进入审计与保留期清理`() {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val records = CopyOnWriteArrayList<ArthasAuditRecord>()
        val runner = ArthasCommandRunner { _, _ -> started.countDown(); gate.await() }
        val audited = CountDownLatch(2)
        val settings = ArthasTaskSettings(maxConcurrent = 1)
        ArthasTaskManager(runner, settings, audit = { records.add(it); audited.countDown() }).use { tasks ->
            val active = tasks.submit(ArthasCommandRequest("运行中", 0)).taskId
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val cancelled = tasks.submit(ArthasCommandRequest("排队取消", 0)).taskId
            val timed = tasks.submit(ArthasCommandRequest("排队超时", 25)).taskId
            repeat(2) { assertEquals(ArthasTaskState.CANCELLED, tasks.cancel(cancelled).state) }
            assertTrue(audited.await(5, TimeUnit.SECONDS))
            assertEquals(ArthasTaskState.TIMED_OUT, tasks.status(timed).state)
            tasks.expireCompleted()
            assertEquals(ArthasTaskState.FAILED, tasks.status(cancelled).state)
            assertEquals(ArthasTaskState.FAILED, tasks.status(timed).state)
            assertEquals(ArthasTaskState.RUNNING, tasks.status(active).state)
            assertEquals(ArthasTaskState.CANCELLED, records.single { it.taskId == cancelled }.state)
            assertEquals(ArthasTaskState.TIMED_OUT, records.single { it.taskId == timed }.state)
            gate.countDown()
        }
    }

    @Test
    fun `中断后正常返回或抛错均不能覆盖超时或取消`() {
        for (timeout in listOf(0L, 20L)) {
            val started = CountDownLatch(1)
            val records = CopyOnWriteArrayList<ArthasAuditRecord>()
            val audited = CountDownLatch(1)
            val pool = Executors.newSingleThreadExecutor()
            val runner = ArthasCommandRunner { _, _ ->
                started.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (interrupted: InterruptedException) {
                    check(timeout > 0) { interrupted }
                }
            }
            ArthasTaskManager(runner, audit = { records.add(it); audited.countDown() }, executor = pool.awaitStart(started)).use { tasks ->
                val id = tasks.submit(ArthasCommandRequest("运行中", timeout)).taskId
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val expected = if (timeout == 0L) ArthasTaskState.CANCELLED else ArthasTaskState.TIMED_OUT
                if (timeout == 0L) tasks.cancel(id)
                pool.submit {}.get(5, TimeUnit.SECONDS)
                assertTrue(audited.await(5, TimeUnit.SECONDS))
                assertEquals(expected, tasks.status(id).state)
                assertEquals(expected, tasks.cancel(id).state)
                assertEquals(expected, records.single().state)
            }
        }
    }

    @Test
    fun `排队有界拒绝不占任务记录且取消立即让位`() {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val runner = ArthasCommandRunner { _, _ -> started.countDown(); gate.await() }
        ArthasTaskManager(runner, ArthasTaskSettings(maxConcurrent = 1)).use { tasks ->
            val request = ArthasCommandRequest("阻塞", 0)
            tasks.submit(request)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val queued = List(16) { tasks.submit(request) }
            assertTrue(queued.all { it.state == ArthasTaskState.QUEUED })
            val rejected = tasks.submit(request)
            assertEquals(ArthasTaskState.FAILED, rejected.state)
            assertTrue(rejected.taskId.isEmpty() && rejected.message.contains("队列"))
            tasks.cancel(queued.first().taskId)
            assertEquals(ArthasTaskState.QUEUED, tasks.submit(request).state)
            gate.countDown()
        }
    }

    @Test
    fun `取消与正常完成同时竞争只发布一个终态和一条审计`() {
        val pool = Executors.newSingleThreadExecutor()
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val records = CopyOnWriteArrayList<ArthasAuditRecord>()
        val runner = ArthasCommandRunner { _, _ -> barrier.await(5, TimeUnit.SECONDS) }
        ArthasTaskManager(runner, audit = { records.add(it) }, executor = pool).use { tasks ->
            repeat(30) {
                val id = tasks.submit(ArthasCommandRequest("短任务", 60_000)).taskId
                barrier.await(5, TimeUnit.SECONDS)
                val actual = tasks.cancel(id)
                pool.submit {}.get(5, TimeUnit.SECONDS)
                assertTrue(actual.state in setOf(ArthasTaskState.SUCCEEDED, ArthasTaskState.CANCELLED))
                assertEquals(actual, tasks.status(id))
                assertEquals(actual.state, records.single { it.taskId == id }.state)
            }
        }
    }

    @Test
    fun `保留期内记录满时明确拒绝关闭后不接受任务`() {
        val tasks = ArthasTaskManager(ArthasCommandRunner { _, _ -> }, executor = InlineExecutorService())
        val request = ArthasCommandRequest("短任务", 0)
        tasks.use {
            val ids = List(256) { tasks.submit(request).taskId }
            val rejected = tasks.submit(request)
            assertEquals(ArthasTaskState.FAILED, rejected.state)
            assertTrue(rejected.taskId.isEmpty() && rejected.message.contains("记录"))
            assertTrue(ids.all { tasks.status(it).state == ArthasTaskState.SUCCEEDED })
        }
        assertEquals(ArthasTaskState.FAILED, tasks.submit(request).state)
    }

    @Test
    fun `无定期清理时满容量优先淘汰最旧终态保留新结果`() {
        val runner = ArthasCommandRunner { _, _ -> }
        val settings = ArthasTaskSettings(completionRetentionMillis = 0)
        ArthasTaskManager(runner, settings, executor = InlineExecutorService()).use { tasks ->
            val request = ArthasCommandRequest("短任务", 0)
            val ids = List(257) { tasks.submit(request).taskId }
            assertEquals(ArthasTaskState.FAILED, tasks.status(ids.first()).state)
            assertTrue(ids.drop(1).all { tasks.status(it).state == ArthasTaskState.SUCCEEDED })
        }
    }

    @Test
    fun `总输出按实际写入截断并拒绝新任务且清理后可再用`() {
        val runner = ArthasCommandRunner { command, output -> output.append(command) }
        val settings = ArthasTaskSettings(maxConcurrent = 1, maxOutputChars = 5)
        ArthasTaskManager(runner, settings, executor = InlineExecutorService()).use { tasks ->
            val request = ArthasCommandRequest("abc", 0)
            val first = tasks.submit(request)
            assertEquals(null, tasks.executeSync("def", 5_000))
            val second = tasks.submit(request)
            assertEquals("abc", tasks.output(first.taskId, 0).content)
            assertEquals("ab", tasks.output(second.taskId, 0).content)
            assertTrue(tasks.output(second.taskId, 0).truncated)
            val rejected = tasks.submit(request)
            assertEquals(ArthasTaskState.FAILED, rejected.state)
            assertTrue(rejected.taskId.isEmpty() && rejected.message.contains("输出"))
            tasks.expireCompleted()
            assertEquals(ArthasTaskState.SUCCEEDED, tasks.submit(request).state)
        }
    }

    @Test
    fun `关闭时已排队的同步调用不再进入运行器`() {
        val active = CountDownLatch(1)
        val syncFinished = CountDownLatch(1)
        val syncRan = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(1) as java.util.concurrent.ThreadPoolExecutor
        val runner = ArthasCommandRunner { command, _ ->
            if (command == "异步") {
                active.countDown()
                CountDownLatch(1).await()
            } else {
                syncRan.countDown()
            }
        }
        val tasks = ArthasTaskManager(runner, audit = { syncFinished.await(5, TimeUnit.SECONDS) }, executor = pool)
        val caller = java.util.concurrent.FutureTask {
            tasks.executeSync("同步", 10_000).also { syncFinished.countDown() }
        }
        tasks.use {
            tasks.submit(ArthasCommandRequest("异步", 0))
            assertTrue(active.await(5, TimeUnit.SECONDS))
            Thread(caller).start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (pool.queue.isEmpty() && System.nanoTime() < deadline) Thread.yield()
            assertEquals(1, pool.queue.size)
        }
        assertEquals(null, caller.get(5, TimeUnit.SECONDS))
        assertEquals(1L, syncRan.count)
    }

    @Test
    fun `同步任务遵守执行并发上限且超时不遗留任务`() {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val runner = ArthasCommandRunner { command, output ->
            if (command == "阻塞") { started.countDown(); gate.await() }
            output.append(command)
        }
        ArthasTaskManager(runner, ArthasTaskSettings(maxConcurrent = 1)).use { tasks ->
            tasks.submit(ArthasCommandRequest("阻塞", 0))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(null, tasks.executeSync("排队", 50))
            gate.countDown()
            assertEquals("完成", tasks.executeSync("完成", 5_000))
        }
    }

    /** 模拟默认保留期结束，生产定时器仍使用真实时钟。 */
    private fun ArthasTaskManager.expireCompleted() =
        cleanupCompleted(System.currentTimeMillis() + ArthasTaskSettings().completionRetentionMillis)

    /** 计时包含排队时间。先确认已进入运行器，避免将运行中断和排队超时混为一谈。 */
    private fun ExecutorService.awaitStart(started: CountDownLatch): ExecutorService {
        val worker = this
        return object : ExecutorService by worker {
            override fun execute(command: Runnable) {
                worker.execute(command)
                assertTrue(started.await(5, TimeUnit.SECONDS))
            }
        }
    }

    /** 同线程直跑的执行器：让「命令何时被处理」不再取决于线程池调度，消除终态断言的时序不确定性。 */
    private class InlineExecutorService : AbstractExecutorService() {
        private var stopped = false

        override fun execute(command: Runnable) = command.run()

        override fun shutdown() {
            stopped = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            return mutableListOf()
        }

        override fun isShutdown() = stopped

        override fun isTerminated() = stopped

        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private class CloseableRunner : ArthasCommandRunner, AutoCloseable {
        @Volatile var closed = false

        override fun run(command: String, output: ArthasTaskOutputBuffer) = Unit

        override fun close() {
            closed = true
        }
    }
}
