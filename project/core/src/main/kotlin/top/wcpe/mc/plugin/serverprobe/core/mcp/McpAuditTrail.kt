package top.wcpe.mc.plugin.serverprobe.core.mcp

import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** MCP 调用审计输入；参数原文仅用于计算哈希，绝不落盘。 */
data class McpAuditRecord(
    val sourceIp: String,
    val tool: String,
    val taskId: String?,
    val durationMillis: Long,
    val result: String,
    val parameters: String,
)

/**
 * 单线程异步写入 JSONL 审计，避免 HTTP 处理线程直接执行磁盘 IO。
 *
 * 轮转与保留:活跃文件超过 [maxFileBytes] 时 gzip 轮转为 `mcp-audit-<epochMs>.jsonl.gz`;
 * gzip 归档超过 [retentionDays] 天(按文件修改时间)自动删除。默认 20MB/30 天。
 */
class McpAuditTrail(
    private val directory: Path,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val retentionDays: Int = DEFAULT_RETENTION_DAYS,
) : AutoCloseable {
    private val file = directory.resolve("mcp-audit.jsonl")
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.SECONDS, ArrayBlockingQueue(MAX_PENDING),
        { task -> Thread(task, "ServerProbe-MCP-Audit").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy(),
    )
    private var closing = false
    private var pending = 0
    private var rejected = 0L
    private var lastWrite: Future<*>? = null

    init {
        Files.createDirectories(directory)
    }

    /** 工具执行前先占位：未完成的调用、已排队记录和正在写入的记录共享同一预算。 */
    internal fun tryReserve(): Boolean {
        val count = synchronized(this) {
            if (!closing && pending < MAX_PENDING) {
                pending++
                return true
            }
            ++rejected
        }
        // 持续过载仅按累计拒绝数的二次幂告警，不输出来源或参数。
        if (count and (count - 1) == 0L) {
            ProbeLogger.warn("MCP 审计已满或正在关闭，累计拒绝 $count 次，待写上限 $MAX_PENDING")
        }
        return false
    }

    fun record(record: McpAuditRecord) {
        if (!tryReserve()) throw RejectedExecutionException("MCP 审计已满或正在关闭")
        recordReserved(record)
    }

    /** 占位后即使遇到停服也必须允许提交。队列只保留摘要，不保留大段参数原文。 */
    internal fun recordReserved(record: McpAuditRecord) {
        var submitted = false
        try {
            val hashed = record.copy(parameters = sha256(record.parameters))
            synchronized(this) {
                lastWrite = executor.submit {
                    try {
                        runCatching { append(hashed) }.onFailure { error ->
                            ProbeLogger.warn("MCP 审计写入失败：${error.javaClass.simpleName}")
                        }
                    } finally {
                        releaseSlot()
                    }
                }
                submitted = true
            }
        } finally {
            if (!submitted) releaseSlot()
        }
    }

    @Synchronized
    private fun releaseSlot() {
        pending--
        if (closing && pending == 0) executor.shutdown()
    }

    /** 单写线程严格按提交顺序执行，等待当前最后一笔即可，不额外挤占满队列。 */
    fun flush() {
        synchronized(this) { lastWrite }?.get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /** 生命周期线程只关入口；由最后一笔审计在写完后关闭执行器。 */
    @Synchronized
    internal fun stopAccepting() {
        closing = true
        if (pending == 0) executor.shutdown()
    }

    internal val drained: Boolean get() = executor.isShutdown

    internal fun fileContent(): String = if (Files.isRegularFile(file)) String(Files.readAllBytes(file), StandardCharsets.UTF_8) else ""

    /** 活跃审计文件超限时 gzip 轮转(mcp-audit-<epochMs>.jsonl.gz),原文件清空复用。 */
    private fun rotateIfNeeded() {
        runCatching {
            if (!Files.isRegularFile(file) || Files.size(file) < maxFileBytes) {
                return
            }
            val archive = uniqueArchivePath()
            try {
                // uniqueArchivePath 已用 createFile 原子占位，这里直接覆盖那个空占位文件。
                // 不能用 CREATE_NEW：文件已存在会抛 FileAlreadyExistsException。
                java.util.zip.GZIPOutputStream(
                    Files.newOutputStream(archive, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING),
                    8192,
                ).use { out ->
                    Files.copy(file, out)
                }
            } catch (error: java.io.IOException) {
                // 写失败则删掉占位，不留一个空归档（空文件会被误认为“轮转成功但无内容”）。
                runCatching { Files.deleteIfExists(archive) }
                throw error
            }
            Files.deleteIfExists(file)
        }.onFailure { error ->
            ProbeLogger.warn("MCP 审计轮转失败：${error.javaClass.simpleName}")
        }
    }

    /**
     * 选一个不会覆盖已有归档的文件名。
     *
     * 只用 System.currentTimeMillis() 做文件名是不够的：同一毫秒内轮转两次就会指向
     * 同一个路径，后写入的 GZIPOutputStream（默认 TRUNCATE）会覆盖掉已有归档——
     * **审计数据被静默丢弃**，而且不报错。
     *
     * 做法：先 CREATE_NEW 占位（原子操作，冲突时抛 FileAlreadyExistsException），
     * 冲突就递增序号重试。上限只是防死循环，不是预期路径。
     */
    private fun uniqueArchivePath(): Path {
        val stamp = System.currentTimeMillis()
        for (suffix in 0 until ARCHIVE_NAME_ATTEMPTS) {
            val name = if (suffix == 0) "mcp-audit-$stamp.jsonl.gz" else "mcp-audit-$stamp-$suffix.jsonl.gz"
            val candidate = directory.resolve(name)
            try {
                Files.createFile(candidate)
                return candidate
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // 该毫秒已被占用，尝试下一个序号
                continue
            }
        }
        error("无法为审计归档分配唯一文件名（同一毫秒冲突 $ARCHIVE_NAME_ATTEMPTS 次）")
    }

    /** 删除超过保留期的 gzip 审计归档(retentionDays<=0 时不清理)。 */
    private fun expireOldArchives() {
        if (retentionDays <= 0) {
            return
        }
        runCatching {
            val cutoff = System.currentTimeMillis() - retentionDays * MILLIS_PER_DAY
            Files.newDirectoryStream(directory, "mcp-audit-*.jsonl.gz").use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { archive ->
                    if (Files.getLastModifiedTime(archive).toMillis() < cutoff) {
                        Files.deleteIfExists(archive)
                    }
                }
            }
        }.onFailure { error ->
            ProbeLogger.warn("MCP 审计归档清理失败：${error.javaClass.simpleName}")
        }
    }

    override fun close() {
        stopAccepting()
        try {
            if (!executor.awaitTermination(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                ProbeLogger.warn("MCP 审计排空超时，剩余 ${synchronized(this) { pending }} 笔将继续在后台写入")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ProbeLogger.warn("等待 MCP 审计排空被中断，将继续在后台写入")
        }
    }

    private fun append(record: McpAuditRecord) {
        rotateIfNeeded()
        expireOldArchives()
        val line = McpJsonWriter.encode(linkedMapOf(
            "timestamp" to System.currentTimeMillis(),
            "sourceIp" to record.sourceIp,
            "tool" to record.tool,
            "taskId" to record.taskId,
            "durationMillis" to record.durationMillis,
            "result" to record.result,
            "parametersSha256" to record.parameters,
        )) + "\n"
        Files.write(file, line.toByteArray(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private companion object {
        const val MAX_PENDING = 256
        const val FLUSH_TIMEOUT_SECONDS = 5L

        /** 活跃审计文件默认轮转阈值(字节):20MB。 */
        const val DEFAULT_MAX_FILE_BYTES: Long = 20L * 1024 * 1024

        /** gzip 归档默认保留天数。 */
        const val DEFAULT_RETENTION_DAYS = 30

        /** 一天的毫秒数。 */
        const val MILLIS_PER_DAY = 86_400_000L

        /** 同一毫秒内的归档文件名冲突最多尝试几个序号。 */
        const val ARCHIVE_NAME_ATTEMPTS = 64
    }
}
