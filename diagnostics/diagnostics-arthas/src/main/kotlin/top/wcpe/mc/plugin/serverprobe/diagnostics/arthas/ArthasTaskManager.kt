package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasCommandRequest
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasControl
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasTaskOutput
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasTaskSnapshot
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasTaskState
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** 执行单条已校验 Arthas 命令的进程内实现。 */
fun interface ArthasCommandRunner {
    fun run(command: String, output: ArthasTaskOutputBuffer)
}

/** 审计只保留命令哈希，不保留 OGNL、源码或其他原文参数。 */
data class ArthasAuditRecord(val taskId: String, val commandHash: String, val durationMillis: Long, val state: ArthasTaskState)

/** Arthas 长任务的资源边界，所有值由 MCP 配置在生命周期创建时提供。 */
data class ArthasTaskSettings(
    val maxConcurrent: Int = DEFAULT_CONCURRENCY,
    val maxOutputChars: Int = DEFAULT_OUTPUT_CHARS,
    val completionRetentionMillis: Long = DEFAULT_COMPLETION_RETENTION_MILLIS,
) {
    init {
        require(maxConcurrent > 0) { "Arthas 并发任务上限必须大于零" }
        require(maxOutputChars > 0) { "Arthas 输出上限必须大于零" }
        require(completionRetentionMillis >= 0) { "Arthas 完成任务保留期不能为负数" }
    }

    private companion object {
        const val DEFAULT_CONCURRENCY = 4
        const val DEFAULT_OUTPUT_CHARS = 64 * 1024 * 1024
        const val DEFAULT_COMPLETION_RETENTION_MILLIS = 60 * 60 * 1_000L
    }
}

/** 单任务和管理器共用预算均按实际写入字符数扣减，未产生输出的任务不预占额度。 */
class ArthasTaskOutputBuffer(private val limit: Int) {
    private var text = StringBuilder()
    private var truncated = false
    private var released = false
    private var shared: AtomicLong? = null

    internal constructor(limit: Int, remaining: AtomicLong) : this(limit) {
        shared = remaining
    }

    @Synchronized fun append(value: String) {
        if (released || truncated) return
        val wanted = minOf(value.length, limit - text.length)
        val available = shared?.getAndUpdate { (it - wanted).coerceAtLeast(0) } ?: wanted.toLong()
        val count = minOf(available, wanted.toLong()).toInt()
        text.append(value, 0, count)
        truncated = count < value.length
    }

    @Synchronized fun slice(offset: Int): Pair<String, Boolean> = text.substring(offset.coerceIn(0, text.length)) to truncated
    @Synchronized fun size(): Int = text.length
    @Synchronized internal fun exhausted(): Boolean = released || truncated
    @Synchronized internal fun completeText(): String? = if (released || truncated) null else text.toString()

    /** 在同一个读点取正文与游标，避免并发追加时跳过未返回的字符。 */
    @Synchronized internal fun read(taskId: String, offset: Int): ArthasTaskOutput =
        ArthasTaskOutput(taskId, text.substring(offset.coerceIn(0, text.length)), text.length, truncated)

    /** 取消后运行器可能仍在收集尾部输出；记录移除后禁止再次扣减预算。 */
    @Synchronized internal fun release() {
        if (released) return
        released = true
        shared?.addAndGet(text.length.toLong())
        text = StringBuilder()
    }
}

/** 专用有界执行器管理长 Arthas 任务、超时、取消和脱敏审计。 */
class ArthasTaskManager(
    private val runner: ArthasCommandRunner,
    private val settings: ArthasTaskSettings = ArthasTaskSettings(),
    private val maxOutputChars: Int = settings.maxOutputChars,
    private val audit: (ArthasAuditRecord) -> Unit = {},
    private val bytecodeReader: (String) -> ByteArray? = { null },
    private val executor: ExecutorService = ThreadPoolExecutor(
        settings.maxConcurrent, settings.maxConcurrent, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(MAX_QUEUED),
    ),
) : ArthasControl, AutoCloseable {
    // 表锁只保护准入和状态转换，命令、审计和输出读写均在锁外进行。
    private val tasks = LinkedHashMap<String, Task>()
    private var closed = false
    private val remaining = AtomicLong(
        minOf(maxOutputChars.toLong() * settings.maxConcurrent, Runtime.getRuntime().maxMemory() / HEAP_DIVISOR),
    )
    private val timeouts = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val cleanup = settings.completionRetentionMillis.takeIf { it > 0 }?.let { retention ->
        timeouts.scheduleWithFixedDelay({ cleanupCompleted() }, retention, retention, TimeUnit.MILLISECONDS)
    }

    override fun submit(request: ArthasCommandRequest): ArthasTaskSnapshot {
        val task = Task(request.command)
        reclaimIfFull()
        synchronized(tasks) {
            if (closed) return rejected("管理器已关闭")
            if (tasks.size >= MAX_RECORDS) return rejected("任务记录已满")
            if (remaining.get() <= 0) return rejected("任务输出总量已满")
            tasks[task.id] = task
        }
        try {
            executor.execute(task.future)
        } catch (_: RejectedExecutionException) {
            synchronized(tasks) { tasks.remove(task.id) }
            return rejected("执行队列已满或执行器已关闭")
        }
        synchronized(tasks) {
            // 内联执行器或极短任务可能已经结束，此时不能再创建持有任务的定时器。
            if (!closed && task.completedAtMillis == 0L && request.timeoutMillis > 0) {
                val delay = request.timeoutMillis - elapsedMillis(task.submitted)
                task.timeout = timeouts.schedule({ finish(task, ArthasTaskState.TIMED_OUT) }, delay, TimeUnit.MILLISECONDS)
            }
            val snapshot = task.snapshot
            return if (snapshot.message.isBlank()) snapshot.copy(message = "已提交") else snapshot
        }
    }

    override fun status(taskId: String): ArthasTaskSnapshot = synchronized(tasks) { tasks[taskId]?.snapshot } ?: missing(taskId)

    override fun output(taskId: String, offset: Int): ArthasTaskOutput {
        val task = synchronized(tasks) { tasks[taskId] } ?: return ArthasTaskOutput(taskId, "任务不存在", offset, false)
        return task.output.read(taskId, offset)
    }

    override fun cancel(taskId: String): ArthasTaskSnapshot {
        val task = synchronized(tasks) { tasks[taskId] } ?: return missing(taskId)
        return finish(task, ArthasTaskState.CANCELLED, "已请求取消")
    }

    /** 读取已加载类字节码（补丁前自动备份）；未提供读取器或类未加载时返回 null。 */
    override fun dumpClassBytes(className: String): ByteArray? = bytecodeReader(className)

    /** 短命令不进任务表，但必须共用执行并发、排队和输出预算，超时或过载返回空值。 */
    override fun executeSync(command: String, timeoutMillis: Long): String? {
        if (synchronized(tasks) { closed } || remaining.get() <= 0) return null
        val buffer = ArthasTaskOutputBuffer(maxOutputChars, remaining)
        val worker = FutureTask<String?> {
            // 排队期间可能已经开始关闭；与异步任务一样在出队时重新检查。
            if (synchronized(tasks) { closed }) return@FutureTask null
            runner.run(command, buffer)
            // 同步接口没有截断标志，不能让调用方误将残缺文本当作完整状态。
            buffer.completeText()
        }
        return try {
            executor.execute(worker)
            worker.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        } catch (_: java.util.concurrent.TimeoutException) {
            null
        } catch (_: java.util.concurrent.CancellationException) {
            null
        } catch (_: RejectedExecutionException) {
            null
        } finally {
            interrupt(worker)
            buffer.release()
        }
    }

    private fun rejectedJfrOutput(output: String?): Boolean {
        val first = output?.trimStart()?.lineSequence()?.firstOrNull() ?: return false
        return first.startsWith("Could not ", true) ||
            first.startsWith("Failed to ", true) ||
            first.startsWith("No recording found", true) ||
            first.startsWith("No recording with ", true) ||
            first.startsWith("Recording not found", true)
    }

    private fun execute(task: Task, command: String) {
        synchronized(tasks) {
            if (closed || task.snapshot.state != ArthasTaskState.QUEUED) return
            task.snapshot = ArthasTaskSnapshot(task.id, ArthasTaskState.RUNNING, "")
            task.started = System.nanoTime()
        }
        // 反射执行的链接错误也必须归档为任务失败并回传，不能让任务线程直接退出。
        @Suppress("TooGenericExceptionCaught")
        try {
            runner.run(command, task.output)
            // 部分 Arthas JFR 命令仅输出失败文本，Shell 正常返回也没有生成产物。
            if (command.trimStart().startsWith("jfr ") && rejectedJfrOutput(task.output.completeText())) {
                finish(task, ArthasTaskState.FAILED, "JFR 命令未执行成功，请查看任务输出")
            } else {
                finish(task, ArthasTaskState.SUCCEEDED)
            }
        } catch (_: InterruptedException) {
            finish(task, ArthasTaskState.CANCELLED)
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            finish(task, ArthasTaskState.FAILED, "Arthas 命令执行失败：${failureType(error)}")
        }
    }

    /** 终态只有一个写入者。排队取消或超时不会进入执行体，也必须登记时间并审计一次。 */
    private fun finish(task: Task, state: ArthasTaskState, message: String = ""): ArthasTaskSnapshot {
        val snapshot = ArthasTaskSnapshot(task.id, state, message)
        synchronized(tasks) {
            if (task.completedAtMillis != 0L) return task.snapshot
            task.snapshot = snapshot
            task.completedAtMillis = System.currentTimeMillis()
        }
        task.timeout?.cancel(false)
        if (state == ArthasTaskState.TIMED_OUT || state == ArthasTaskState.CANCELLED) interrupt(task.future)
        val record = ArthasAuditRecord(task.id, task.commandHash, elapsedMillis(task.started), state)
        runCatching { audit(record) }.onFailure { ProbeLogger.warn("Arthas 终态审计失败：${it.javaClass.simpleName}") }
        return snapshot
    }

    private fun interrupt(worker: FutureTask<*>) {
        if (worker.cancel(true)) (executor as? ThreadPoolExecutor)?.remove(worker)
    }

    /** 先拒绝新任务并队列清场，再由运行器还原增强类、关闭加载器。 */
    override fun close() {
        val removed = synchronized(tasks) {
            if (closed) return
            closed = true
            tasks.values.toList().also { tasks.clear() }
        }
        cleanup?.cancel(false)
        timeouts.shutdownNow()
        removed.forEach { task ->
            finish(task, ArthasTaskState.CANCELLED)
            task.output.release()
        }
        executor.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) }
        (runner as? AutoCloseable)?.let { closeable -> runCatching { closeable.close() } }
    }

    /** 保留期为零时不按时间删除；达到硬上限后才按完成顺序为新任务腾出空间。 */
    private fun reclaimIfFull() {
        if (synchronized(tasks) { tasks.size < MAX_RECORDS && remaining.get() > 0 }) return
        if (settings.completionRetentionMillis > 0) return cleanupCompleted()
        while (true) {
            val removed = synchronized(tasks) {
                if (tasks.size < MAX_RECORDS && remaining.get() > 0) return
                val oldest = tasks.values.asSequence().filter { it.completedAtMillis > 0 }.minByOrNull { it.completedAtMillis } ?: return
                tasks.remove(oldest.id)
                oldest
            }
            removed.output.release()
        }
    }

    /** 清理已完成且超过保留期的任务，运行中任务绝不移除。 */
    internal fun cleanupCompleted(nowMillis: Long = System.currentTimeMillis()) {
        if (settings.completionRetentionMillis == 0L) return
        val deadline = nowMillis - settings.completionRetentionMillis
        val removed = synchronized(tasks) {
            tasks.values.filter { it.completedAtMillis in 1..deadline }.onEach { tasks.remove(it.id) }
        }
        removed.forEach { it.output.release() }
    }

    private fun rejected(reason: String) = ArthasTaskSnapshot("", ArthasTaskState.FAILED, "Arthas 拒绝提交：$reason")
    private fun missing(taskId: String) = ArthasTaskSnapshot(taskId, ArthasTaskState.FAILED, "Arthas 任务不存在")
    private fun elapsedMillis(started: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

    private fun sha256(value: String) =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun failureType(error: Throwable): String {
        val phase = (error as? ArthasExecutionFailure)?.phase?.plus(":") ?: ""
        val source = (error as? ArthasExecutionFailure)?.cause ?: error
        val target = (source as? InvocationTargetException)?.targetException ?: source.cause ?: source
        return phase + target.javaClass.simpleName
    }

    // 任务表只保留命令哈希。命令原文随执行体完成或取消，由 FutureTask 释放。
    private inner class Task(command: String) {
        val id = UUID.randomUUID().toString()
        val commandHash = sha256(command)
        val output = ArthasTaskOutputBuffer(maxOutputChars, remaining)
        val submitted = System.nanoTime()
        var started = submitted
        var snapshot = ArthasTaskSnapshot(id, ArthasTaskState.QUEUED, "")
        val future = FutureTask { execute(this, command) }
        var timeout: Future<*>? = null
        var completedAtMillis: Long = 0
    }

    private companion object {
        const val MAX_QUEUED = 16
        const val MAX_RECORDS = 256
        // 字符可能占两个字节，还须为构建器扩容、读取副本和服务器本身留出空间。
        const val HEAP_DIVISOR = 8L
    }
}
