package top.wcpe.mc.plugin.serverprobe.core.forensics

import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkForensicsStatus
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketPage
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketRecord
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 仅由单独写线程接触 SQLite 的本地数据包取证库。
 *
 * 网络线程只调用无阻塞 [enqueue]；数据库写入、保留清理和压缩均在 [writerThread] 中完成。
 */
class SqlitePacketForensicsStore(
    private val databasePath: Path,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val retentionDays: Int = DEFAULT_RETENTION_DAYS,
    private val maxDatabaseBytes: Long = DEFAULT_MAX_DATABASE_BYTES,
    private val hooks: Hooks = Hooks(),
) : PacketForensicsStore {

    /** 可替换的驱动/告警/启动整理钩子与启动模式；除默认关闭的只读启动外，生产使用默认整理路径。 */
    data class Hooks(
        // 驱动装载走静态实例化而非 Class.forName：sqlite-jdbc 是 compileOnly 编译期可见，
        // 直接 new 即触发类初始化与 DriverManager 自注册，插件类加载器环境下语义相同。
        // 运行时驱动缺失（发行未打包）时此 lambda 内抛 NoClassDefFoundError，失败路径不变。
        val driverLoader: () -> Unit = { org.sqlite.JDBC() },
        val onWarning: (String) -> Unit = ProbeLogger::warn,
        val nowMs: () -> Long = System::currentTimeMillis,
        val startupCompactor: ((Connection) -> Unit)? = null,
        val retentionDaysProvider: (() -> Int)? = null,
        val maxDatabaseBytesProvider: (() -> Long)? = null,
        val startWritable: Boolean = true,
        val runStartupCompaction: Boolean = true,
    )

    private val queue = ArrayBlockingQueue<PacketForensicsObservation>(queueCapacity.coerceAtLeast(1))
    private val writesClosed = AtomicBoolean(!hooks.startWritable)
    private val shutdown = AtomicBoolean(false)
    private val available = AtomicBoolean(false)
    private val preparing = AtomicBoolean(false)
    private val writerReady = AtomicBoolean(false)
    private val startupCompactionPending = AtomicBoolean(!hooks.runStartupCompaction)
    private val pending = AtomicInteger(0)
    private val progress = WriterProgress()
    private val firstReadOnlyMaintenance = AtomicBoolean(false)
    private val dropped = AtomicLong(0)

    @Volatile
    private var unavailableReason: String? = null

    private var lastPruneMs = Long.MIN_VALUE
    private var lastIdleCheckpointMs = Long.MIN_VALUE
    private var lastIdleCompactMs = Long.MIN_VALUE
    private var safeRetentionDays = retentionDays
    private var pendingRetentionDays: Int? = null
    private var pendingRetentionSinceMs = Long.MIN_VALUE
    private var safeMaxDatabaseBytes = maxDatabaseBytes
    private var pendingMaxDatabaseBytes: Long? = null
    private var pendingMaxBytesSinceMs = Long.MIN_VALUE
    private val writerThread: Thread? = initialize()

    /** 网络线程仅复制好的不可变元数据引用并立即返回，绝不等待数据库。 */
    override fun enqueue(observation: PacketForensicsObservation): Boolean {
        if (!available.get() || writesClosed.get() || shutdown.get()) {
            return false
        }
        pending.incrementAndGet()
        if (queue.offer(observation)) {
            return true
        }
        if (pending.decrementAndGet() == 0) progress.signal()
        dropped.incrementAndGet()
        return false
    }

    /** 读取方自行承担数据库读取线程语义；查询条件先收敛再使用参数绑定拼接。 */
    override fun query(query: NetworkPacketQuery): NetworkPacketPage {
        validateQuery(query)
        return runCatching { openConnection().use { connection -> query(connection, query) } }
            .getOrElse { error ->
                hooks.onWarning("SQLite 查询失败，本次返回空结果：${error.javaClass.simpleName}")
                NetworkPacketPage.empty()
            }
    }

    override fun status(): NetworkForensicsStatus = NetworkForensicsStatus.builder()
        .available(available.get())
        .droppedRecords(dropped.get())
        .unavailableReason(if (preparingForWrites()) PREPARING_REASON else unavailableReason)
        .build()

    /** 驱动可用、写线程完成启动整理且未关闭才算活动；整理期不算可写。 */
    override fun isActive(): Boolean = available.get() && !writesClosed.get() && !shutdown.get()

    /** 启动整理未完成时只是准备中，不能把「已开启」回执给运维。 */
    override fun isPreparing(): Boolean = preparingForWrites() && !shutdown.get()

    private fun preparingForWrites(): Boolean =
        preparing.get() || (!writesClosed.get() && startupCompactionPending.get())

    /** 等待启动整理完成；长时间迁移期间调用方可据 false 继续暴露准备中状态。 */
    fun awaitReady(timeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS): Boolean =
        progress.await(timeoutMillis) { !preparingForWrites() || shutdown.get() || unavailableReason != null } && isActive()

    /** 等待写线程提交批次并完成对应的过期清理和增量回收。 */
    fun awaitIdle(timeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS): Boolean =
        progress.await(timeoutMillis) { pending.get() == 0 }

    /** 只读启动仍需完成一次保留清理，不能用空查询结果推断维护成功。 */
    internal fun awaitReadOnlyMaintenance(timeoutMillis: Long): Boolean =
        progress.await(timeoutMillis) {
            firstReadOnlyMaintenance.get() || shutdown.get() || unavailableReason != null
        } && firstReadOnlyMaintenance.get()

    /** 当前取证文件及 WAL/共享内存辅助文件的物理占用。 */
    fun databaseBytes(): Long = databaseFiles().sumOf { path -> Files.size(path) }

    /** Schema 与写线程已成功建立时，即使尚未开启采集或采集失败，也仍可能读取既有证据。 */
    fun canServeReads(): Boolean = writerThread != null

    /** 停止接收新记录并等待既有队列排空；写线程保留为只读库的过期清理与 checkpoint 线程。 */
    fun closeWrites() {
        writesClosed.set(true)
        available.set(false)
        progress.signal()
        awaitIdle(CLOSE_TIMEOUT_MILLIS)
    }

    /** 重新打开同一个写线程的采集入口，避免 off/on 后在同一数据库上并发启动第二个写线程。 */
    fun reopenWrites(): Boolean {
        val thread = writerThread ?: return false
        if (shutdown.get() || !thread.isAlive) {
            return false
        }
        writesClosed.set(false)
        if (startupCompactionPending.get()) {
            preparing.set(true)
        }
        if (writerReady.get() && !startupCompactionPending.get()) {
            available.set(true)
        }
        return true
    }

    /** 完全关闭存储；运行期 `off` 只走 [closeWrites] 以保留历史查询与过期清理。 */
    override fun close() {
        writesClosed.set(true)
        shutdown.set(true)
        progress.signal()
        writerThread?.join(CLOSE_TIMEOUT_MILLIS)
        available.set(false)
    }

    /** 构造阶段只启动写线程；驱动加载、目录创建和 Schema 初始化全部在线程内完成，绝不占用服务器启用线程。 */
    // SQLite JDBC 还可能在加载本地原生库时抛 Error，必须按降级而非阻断插件，故 catch(Throwable) 有意为之。
    @Suppress("TooGenericExceptionCaught")
    private fun initialize(): Thread? = try {
        preparing.set(true)
        Thread(::writeLoop, WRITER_THREAD_NAME).apply {
            isDaemon = true
            start()
        }
    } catch (error: Throwable) {
        preparing.set(false)
        markUnavailable("SQLite 写线程不可用，数据包取证已关闭：${error.javaClass.simpleName}")
        null
    }

    /** 单写线程按有限批次提交，任何数据库 IO 都不会落到 Netty EventLoop。 */
    private fun writeLoop() {
        runCatching {
            prepareDatabase()
            openConnection().use { connection ->
                // 启动整理（存量库 auto_vacuum 迁移 / 超限压缩）可能要做一次全库 VACUUM，
                // 对数 GB 库存量库耗时数分钟——必须放在写线程异步执行，绝不能在
                // 插件启用线程上阻塞服务器启动。整理完成前 storage 只处于 preparing：
                // 不报告可用、不接受写入，避免「已开启」回执后队列在不可消费窗口溢出的假象。
                var compacted = false
                try {
                    if (hooks.runStartupCompaction) {
                        if (hooks.startupCompactor == null) compactAtStartup(connection) else hooks.startupCompactor.invoke(connection)
                    }
                    compacted = true
                } finally {
                    if (compacted && !shutdown.get()) {
                        writerReady.set(true)
                        if (!writesClosed.get() && !startupCompactionPending.get()) {
                            available.set(true)
                        }
                    }
                    preparing.set(false)
                    progress.signal()
                }
                while (!shutdown.get() || queue.isNotEmpty()) {
                    runPendingStartupCompaction(connection)
                    val batch = takeBatch()
                    if (batch == null) {
                        maintainIdleStore(connection)
                        continue
                    }
                    try {
                        writeBatch(connection, batch)
                    } finally {
                        if (pending.addAndGet(-batch.size) == 0) progress.signal()
                    }
                }
            }
        }.onFailure { error ->
            preparing.set(false)
            markUnavailable(writeFailureReason(error))
            drainPending()
            progress.signal()
        }
    }

    private fun maintainIdleStore(connection: Connection) {
        if (writesClosed.get()) {
            pruneExpiredWhenIdle(connection)
            if (firstReadOnlyMaintenance.compareAndSet(false, true)) progress.signal()
        }
        checkpointWhenIdle(connection)
    }

    /** 写线程内完成全部冷启动磁盘初始化，服务器启用线程只负责启动该线程。 */
    private fun prepareDatabase() {
        databasePath.parent?.let(Files::createDirectories)
        hooks.driverLoader()
        openSchemaConnection().use(::createSchema)
    }

    private fun writeFailureReason(error: Throwable): String = when (error) {
        is ClassNotFoundException, is NoClassDefFoundError ->
            "SQLite JDBC 驱动不可用，数据包取证已关闭：${error.javaClass.simpleName}"
        else -> "SQLite 写入失败，数据包取证已关闭：${error.javaClass.simpleName}"
    }

    /** 默认关闭启动时跳过的迁移/超限整理，在重新开启采集前仍在唯一写线程内补齐。 */
    private fun runPendingStartupCompaction(connection: Connection) {
        if (writesClosed.get() || !startupCompactionPending.get()) {
            return
        }
        preparing.set(true)
        startupCompactionPending.set(false)
        available.set(false)
        var compacted = false
        try {
            compactAtStartup(connection)
            compacted = true
        } finally {
            if (compacted && !writesClosed.get() && !shutdown.get()) {
                available.set(true)
            }
            preparing.set(false)
            progress.signal()
        }
    }

    /**
     * 写空闲窗口做被动 checkpoint：低峰期把 WAL 帧回放进主库，避免高峰写入
     * 与 checkpoint 挤在同一时段。PASSIVE 模式不阻塞读写、失败即跳过，
     * 只负责"能推多少推多少"，真正的截断交给清理后的 [compact]。
     */
    private fun checkpointWhenIdle(connection: Connection) {
        val now = hooks.nowMs()
        if (lastIdleCheckpointMs != Long.MIN_VALUE && now - lastIdleCheckpointMs < IDLE_CHECKPOINT_INTERVAL_MILLIS) {
            return
        }
        lastIdleCheckpointMs = now
        runCatching {
            connection.createStatement().use { statement ->
                statement.execute(QUERY_CHECKPOINT_PASSIVE)
            }
        }
    }

    /** 至少等待一条记录，再无阻塞地补齐当前批次。 */
    private fun takeBatch(): List<PacketForensicsObservation>? {
        val first = queue.poll(WRITER_POLL_MILLIS, TimeUnit.MILLISECONDS) ?: return null
        return buildList(batchSize.coerceAtLeast(1)) {
            add(first)
            queue.drainTo(this, batchSize.coerceAtLeast(1) - 1)
        }
    }

    /** 一批记录只提交一次事务，随后在同一写线程执行限频清理。 */
    private fun writeBatch(connection: Connection, batch: List<PacketForensicsObservation>) {
        connection.autoCommit = false
        // 批量提交失败需对任意异常回滚后原样上抛,不允许吞掉,故 catch(Exception) 有意为之。
        @Suppress("TooGenericExceptionCaught")
        try {
            connection.prepareStatement(INSERT_SQL).use { statement ->
                batch.forEach { observation -> bindInsert(statement, observation); statement.addBatch() }
                statement.executeBatch()
            }
            connection.commit()
        } catch (error: Exception) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = true
        }
        pruneIfDue(connection)
    }

    /**
     * 过期清理每分钟至多一次；容量上限每批检查，溢出即从最早证据开始删除。
     *
     * 机械盘友好约束：删除循环内**不**做全库 VACUUM。删除产生的空闲页交给
     * `auto_vacuum=INCREMENTAL` 登记的 freelist，循环结束后统一做一次
     * `incremental_vacuum` 分批回收 + `wal_checkpoint(TRUNCATE)` 收敛 WAL。
     * 全量 VACUUM 会把整库拷贝进数 GB 临时文件再写回，在机械盘上是双倍写放大，
     * 故从热路径彻底移除，仅保留低频启动压缩（见 [compactAtStartup]）。
     */
    private fun pruneIfDue(connection: Connection) {
        var deleted = deleteExpiredIfDue(connection)
        while (liveDatabaseBytes(connection) > currentMaxDatabaseBytes().coerceAtLeast(0)) {
            val batchDeleted = deleteOldest(connection)
            if (batchDeleted <= 0) {
                break
            }
            deleted += batchDeleted
        }
        if (deleted > 0) {
            compact(connection)
        }
    }

    /**
     * 使用时间与自增标识的复合顺序删除，确保并列时间戳也严格最早优先。
     * 分批删除，单批不超过 [PRUNE_BATCH_SIZE]×[PRUNE_EXPIRED_BATCHES] 行，
     * 避免 60 天数据单语句删除形成巨型事务把 WAL 一次性撑爆。
     */
    private fun deleteExpired(connection: Connection, cutoffMs: Long): Int {
        var total = 0
        repeat(PRUNE_EXPIRED_BATCHES) {
            val batchDeleted = connection.prepareStatement(DELETE_EXPIRED_SQL).use { statement ->
                statement.setLong(1, cutoffMs)
                statement.setInt(2, PRUNE_BATCH_SIZE)
                statement.executeUpdate()
            }
            total += batchDeleted
            if (batchDeleted < PRUNE_BATCH_SIZE) {
                return total
            }
        }
        return total
    }

    /**
     * 启动迁移专用的彻底过期清理：分批循环直至删完（不带运行期的批数封顶）。
     * 仅用于 [compactAtStartup] 的先删后压——它是启动一次性路径，不在运行期热路径；
     * 分批仍是小事务，区别只在不提前收手。返回删除总行数。
     */
    private fun deleteExpiredFully(connection: Connection, cutoffMs: Long): Int {
        var total = 0
        while (true) {
            val batchDeleted = connection.prepareStatement(DELETE_EXPIRED_SQL).use { statement ->
                statement.setLong(1, cutoffMs)
                statement.setInt(2, PRUNE_BATCH_SIZE)
                statement.executeUpdate()
            }
            total += batchDeleted
            if (batchDeleted < PRUNE_BATCH_SIZE) {
                return total
            }
        }
    }

    /** 停止采集后的空闲窗口仍按最新保留期清理敏感证据，并持续消化删除留下的空闲页。 */
    private fun pruneExpiredWhenIdle(connection: Connection) {
        if (deleteExpiredIfDue(connection) > 0) {
            compact(connection)
            return
        }
        val now = hooks.nowMs()
        if (lastIdleCompactMs != Long.MIN_VALUE && now - lastIdleCompactMs < PRUNE_INTERVAL_MILLIS) {
            return
        }
        lastIdleCompactMs = now
        if (pragmaLong(connection, QUERY_FREELIST_COUNT) > 0) {
            compact(connection)
        }
    }

    /**
     * 保留期缩短属于不可逆删除输入。托管下发在自检通过前可能短暂暴露新值，
     * 故缩限先观察一个宽限窗口；自检失败回退时窗口随之取消，不会误删证据。
     */
    private fun currentRetentionDays(): Int {
        val configured = hooks.retentionDaysProvider?.invoke() ?: retentionDays
        if (configured >= safeRetentionDays) {
            safeRetentionDays = configured
            pendingRetentionDays = null
            return configured
        }
        val now = hooks.nowMs()
        if (pendingRetentionDays != configured || now < pendingRetentionSinceMs) {
            pendingRetentionDays = configured
            pendingRetentionSinceMs = now
            return safeRetentionDays
        }
        if (now - pendingRetentionSinceMs < DESTRUCTIVE_CONFIG_GRACE_MILLIS) {
            return safeRetentionDays
        }
        safeRetentionDays = configured
        pendingRetentionDays = null
        return configured
    }

    /** 容量下限同样先观察宽限窗口；升限立即生效，降限在配置稳定后才允许淘汰证据。 */
    private fun currentMaxDatabaseBytes(): Long {
        val configured = hooks.maxDatabaseBytesProvider?.invoke() ?: maxDatabaseBytes
        if (configured >= safeMaxDatabaseBytes) {
            safeMaxDatabaseBytes = configured
            pendingMaxDatabaseBytes = null
            return configured
        }
        val now = hooks.nowMs()
        if (pendingMaxDatabaseBytes != configured || now < pendingMaxBytesSinceMs) {
            pendingMaxDatabaseBytes = configured
            pendingMaxBytesSinceMs = now
            return safeMaxDatabaseBytes
        }
        if (now - pendingMaxBytesSinceMs < DESTRUCTIVE_CONFIG_GRACE_MILLIS) {
            return safeMaxDatabaseBytes
        }
        safeMaxDatabaseBytes = configured
        pendingMaxDatabaseBytes = null
        return configured
    }

    private fun deleteExpiredIfDue(connection: Connection): Int {
        val now = hooks.nowMs()
        if (lastPruneMs != Long.MIN_VALUE && now - lastPruneMs < PRUNE_INTERVAL_MILLIS) {
            return 0
        }
        lastPruneMs = now
        return deleteExpired(connection, now - currentRetentionDays().coerceAtLeast(0) * DAY_MILLIS)
    }

    /** 删除一个小批次，避免容量回收时生成过大的单次 SQLite 事务。 */
    private fun deleteOldest(connection: Connection): Int {
        val count = recordCount(connection)
        val removable = count - 1
        if (removable <= 0) {
            return 0
        }
        val batchSize = capacityDeleteBatchSize(connection, count).coerceAtMost(removable)
        if (batchSize <= 0) {
            return 0
        }
        return connection.prepareStatement(DELETE_OLDEST_SQL).use { statement ->
            statement.setInt(1, batchSize)
            statement.executeUpdate()
        }
    }

    /**
     * 按当前有效页水位估算本批最多淘汰多少条。
     *
     * 固定 1000 条一批对小型或刚超限的库太粗：超限 1 KiB 也可能把不足 1000 条的
     * 既有证据一次清空。用平均行占用估算最小必要行数，删除后重新测量；记录大小
     * 不均时最多多循环几批，不会为凑批次牺牲大量仍有保留价值的证据。
     */
    private fun capacityDeleteBatchSize(connection: Connection, count: Int): Int {
        val liveBytes = liveDatabaseBytes(connection)
        val excessBytes = liveBytes - currentMaxDatabaseBytes().coerceAtLeast(0)
        if (excessBytes <= 0 || count <= 0) {
            return 0
        }
        val averageRowBytes = liveBytes.toDouble() / count
        val estimatedRows = kotlin.math.ceil(excessBytes.toDouble() / averageRowBytes).toLong().coerceAtLeast(1)
        return estimatedRows
            .coerceAtMost(PRUNE_BATCH_SIZE.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

    /** 容量清理始终保留最新一条证据，除非该单条自身已经超过运维配置的极小上限。 */
    private fun recordCount(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery(QUERY_RECORD_COUNT).use { result ->
                result.next()
                result.getInt(1)
            }
        }

    /**
     * 主库有效数据的近似字节水位：已用页 × 页大小。
     *
     * 容量淘汰不能看主库物理文件大小：DELETE 释放的页会先进入 freelist 供复用，
     * 文件本身不会在删除瞬间缩小；WAL 又会被淘汰动作本身继续写大。若按物理文件
     * 循环判断，刚超限一点也会一路删到只剩最新一条。这里只看 `page_count - freelist_count`
     * 对应的有效页水位，WAL/空闲页回收交给删除后的 compact/checkpoint。
     */
    private fun liveDatabaseBytes(connection: Connection): Long {
        val pageSize = pragmaLong(connection, QUERY_PAGE_SIZE)
        val pageCount = pragmaLong(connection, QUERY_PAGE_COUNT)
        val freelistCount = pragmaLong(connection, QUERY_FREELIST_COUNT)
        val usedPages = (pageCount - freelistCount).coerceAtLeast(0)
        return pagesToBytes(pageSize, usedPages)
    }

    /** 主库文件页分配的近似物理水位；WAL 不在这里计入，避免把可 checkpoint 的帧误判成主库膨胀。 */
    private fun physicalDatabaseBytes(connection: Connection): Long {
        val pageSize = pragmaLong(connection, QUERY_PAGE_SIZE)
        val pageCount = pragmaLong(connection, QUERY_PAGE_COUNT)
        return pagesToBytes(pageSize, pageCount.coerceAtLeast(0))
    }

    private fun pagesToBytes(pageSize: Long, pages: Long): Long {
        if (pageSize > 0 && pages > Long.MAX_VALUE / pageSize) {
            return Long.MAX_VALUE
        }
        return pages * pageSize
    }

    /** pragma 读取失败时本轮按 0 处理；写入异常仍由外层失败降级，下一轮正常清理会重新测量。 */
    private fun pragmaLong(connection: Connection, sql: String): Long = runCatching {
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }.getOrDefault(0L)

    /**
     * 删除后以增量方式回收空闲页并收敛 WAL，**不做全库 VACUUM**。
     *
     * `auto_vacuum=INCREMENTAL` 已在建库时开启（[createSchema]），被删除的页进入
     * freelist；`PRAGMA incremental_vacuum(N)` 每次至多把 N 个空闲页从文件尾部截掉，
     * 单步代价有界、不会像 VACUUM 那样整库拷贝进 etilqs 临时文件。随后
     * `wal_checkpoint(TRUNCATE)` 把已回放的 WAL 帧归零，避免 WAL 长期钉在上限。
     */
    private fun compact(connection: Connection) {
        runCatching {
            connection.createStatement().use { statement ->
                // 必须用 executeUpdate：sqlite-jdbc 只有这条路走 sqlite3_exec，会把 PRAGMA 执行到底；
                // execute/executeQuery 按结果集步进，而该 PRAGMA 产出零列行，第一次步进后就会被中止。
                statement.executeUpdate(QUERY_INCREMENTAL_VACUUM)
                statement.execute(QUERY_CHECKPOINT)
            }
        }.onFailure { error ->
            hooks.onWarning("SQLite 取证库压缩失败，将在下次清理重试：${error.javaClass.simpleName}")
        }
    }

    /**
     * 启动期一次性整理，只在启动这个低密度窗口执行，运行期热路径不再做全库 VACUUM。
     *
     * 两件事合一：
     * 1. **auto_vacuum 迁移**：`PRAGMA auto_vacuum` 的模式在库创建时固化，事后修改
     *    必须借助一次 VACUUM 才会重建页结构生效。生产存量库实测为 NONE(0)——
     *    早期版本在建表后才设置该 pragma，从未真正生效。若检测到非 INCREMENTAL(2)，
     *    先置 INCREMENTAL 再 VACUUM 完成迁移，此后删除的页才会进 freelist、
     *    `incremental_vacuum` 才有页可收。
     * 2. **超限整理**：先按有效页淘汰证据；已是 incremental 模式的库只做整段
     *    incremental vacuum 回收空闲页，绝不因少量空闲页触发整库重写。
     *
     * 全库 VACUUM 只保留给 auto_vacuum 迁移这一次；其余路径一律走增量回收。
     */
    private fun compactAtStartup(connection: Connection) {
        val autoVacuumMode = readAutoVacuumMode(connection)
        val needsMigration = autoVacuumMode != AUTO_VACUUM_INCREMENTAL
        val maxBytes = currentMaxDatabaseBytes().coerceAtLeast(0)
        val effectiveOversized = liveDatabaseBytes(connection) > maxBytes
        val physicalOversized = physicalDatabaseBytes(connection) > maxBytes
        if (!needsMigration && !effectiveOversized && !physicalOversized) {
            return
        }
        // 整库整理与 journal 切换都要求无其他连接持锁；查询连接用完即关，
        // 竞争窗口很短，busy_timeout 之外的瞬时冲突用有限退避重试吸收。
        repeat(STARTUP_COMPACT_MAX_ATTEMPTS) { attempt ->
            val succeeded = runCatching {
                connection.createStatement().use { statement ->
                    if (needsMigration) {
                        // auto_vacuum 在 WAL 下修改静默无效，必须先切回 rollback 模式，
                        // 经 VACUUM 重建页结构后生效，最后切回 WAL。
                        statement.execute(QUERY_JOURNAL_DELETE)
                        statement.execute(QUERY_AUTO_VACUUM)
                    }
                    // 先删后收：超限大库里大量是已过期/超量的死数据，先分批删除
                    // 能把后续回收范围压到存活水位。删除走分批小事务，避免单语句
                    // 巨型事务本身又成为写放大源。
                    val cutoffMs = hooks.nowMs() - currentRetentionDays().coerceAtLeast(0) * DAY_MILLIS
                    deleteExpiredFully(connection, cutoffMs)
                    while (liveDatabaseBytes(connection) > maxBytes && deleteOldest(connection) > 0) {
                        // 容量循环按有效页水位淘汰；物理文件中的空闲页交给随后的增量回收。
                    }
                    if (needsMigration) {
                        statement.execute(QUERY_VACUUM)
                        statement.execute(QUERY_WAL)
                    } else {
                        // 已是 incremental 模式时，空闲页只需截断/搬页回收，绝不为少量空闲页整库重写。
                        statement.executeUpdate(QUERY_INCREMENTAL_VACUUM_ALL)
                    }
                    statement.execute(QUERY_CHECKPOINT)
                }
            }.isSuccess
            if (succeeded) {
                if (needsMigration) {
                    hooks.onWarning("SQLite 取证库已迁移为 incremental auto-vacuum，后续删除页将增量回收")
                }
                return
            }
            // 失败（多为锁冲突）时先尽力切回 WAL，退避后重试；重试耗尽才放弃本轮迁移。
            if (needsMigration) {
                runCatching {
                    connection.createStatement().use { statement -> statement.execute(QUERY_WAL) }
                }
            }
            if (attempt + 1 < STARTUP_COMPACT_MAX_ATTEMPTS) {
                runCatching { Thread.sleep(STARTUP_COMPACT_RETRY_BACKOFF_MILLIS) }
            }
        }
        hooks.onWarning("SQLite 取证库启动整理多次重试仍失败，留待下次启动再试（不影响运行期增量回收）")
    }

    /** 读取当前库的 auto_vacuum 模式（0=NONE 1=FULL 2=INCREMENTAL），查询失败按 NONE 处理。 */
    private fun readAutoVacuumMode(connection: Connection): Int =
        runCatching {
            connection.createStatement().use { statement ->
                statement.executeQuery(QUERY_AUTO_VACUUM_MODE).use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }.getOrDefault(AUTO_VACUUM_NONE)

    /** 构造动态过滤 SQL，同时始终使用预编译参数，避免查询条件形成注入面。 */
    private fun query(connection: Connection, query: NetworkPacketQuery): NetworkPacketPage {
        val parameters = ArrayList<Any>()
        val sql = StringBuilder(SELECT_PREFIX).apply {
            append(" captured_at_ms >= ? AND captured_at_ms <= ?")
            parameters += query.sinceMs!!
            parameters += query.untilMs!!
            appendOptional(this, "direction", query.direction?.name, parameters)
            appendOptional(this, "packet_type", query.packetType, parameters)
            appendOptional(this, "channel", query.channel, parameters)
            appendOptional(this, "player_uuid", query.playerUuid, parameters)
            appendOptional(this, "player_name", query.playerName, parameters)
            appendOptional(this, "ip", query.ip, parameters)
            appendCursor(this, query, parameters)
            append(" ORDER BY captured_at_ms DESC, id DESC LIMIT ?")
            parameters += query.limit + 1
        }
        return connection.prepareStatement(sql.toString()).use { statement ->
            parameters.forEachIndexed { index, value -> bindQuery(statement, index + 1, value) }
            statement.executeQuery().use { result -> page(result, query.limit) }
        }
    }

    /** 读取一条额外记录以判定下一页，而不把该条交给调用方。 */
    private fun page(result: ResultSet, limit: Int): NetworkPacketPage {
        val records = ArrayList<NetworkPacketRecord>(limit)
        while (result.next() && records.size <= limit) {
            records += record(result)
        }
        val hasNext = records.size > limit
        if (hasNext) {
            records.removeAt(records.lastIndex)
        }
        val cursor = records.lastOrNull()
        return NetworkPacketPage.builder()
            .records(records)
            .nextCursorCapturedAtMs(cursor?.capturedAtMs)
            .nextCursorId(cursor?.id)
            .hasNextPage(hasNext)
            .build()
    }

    /** 将数据库行转换为 API 不可变模型，二进制白名单载荷返回安全的 Base64 文本。 */
    private fun record(result: ResultSet): NetworkPacketRecord = NetworkPacketRecord.builder()
        .id(result.getLong("id"))
        .capturedAtMs(result.getLong("captured_at_ms"))
        .direction(enumValueOf(result.getString("direction")))
        .playerUuid(result.getString("player_uuid"))
        .playerName(result.getString("player_name"))
        .ip(result.getString("ip"))
        .packetType(result.getString("packet_type"))
        .channel(result.getString("channel"))
        .originalLength(result.getInt("original_length"))
        .payloadSha256(result.getString("payload_sha256"))
        .payloadBase64(result.getBytes("payload")?.let(Base64.getEncoder()::encodeToString))
        .payloadCaptured(result.getBoolean("payload_captured"))
        .payloadTruncated(result.getBoolean("payload_truncated"))
        .build()

    /** 统一 SQLite 连接初始化；WAL 与 busy_timeout 只作用于取证库。 */
    private fun openConnection(): Connection = DriverManager.getConnection(databaseUrl()).also { connection ->
        connection.createStatement().use { statement ->
            statement.execute(QUERY_WAL)
            statement.execute(QUERY_BUSY_TIMEOUT)
            statement.execute(QUERY_SYNCHRONOUS)
            statement.execute(QUERY_WAL_AUTOCHECKPOINT)
        }
    }

    /** schema 初始化专用连接：不带 WAL，避免 auto_vacuum 在 WAL 下静默失效（见 [createSchema]）。 */
    private fun openSchemaConnection(): Connection = DriverManager.getConnection(databaseUrl()).also { connection ->
        connection.createStatement().use { statement ->
            statement.execute(QUERY_BUSY_TIMEOUT)
        }
    }

    /**
     * 新库创建 Schema 与索引；旧库重复执行保持幂等。
     *
     * `PRAGMA auto_vacuum` 在 WAL 模式下修改**静默无效**（SQLite 文档行为，实证：
     * WAL 下设置后读回仍为 0），只能在 rollback 模式（delete）或经 VACUUM 重建生效。
     * 因此本方法特意用 [openSchemaConnection]（rollback）：新建空库先置 INCREMENTAL 再
     * 建表，此后连接切回 WAL 时该设置随库保留。存量已是 WAL 的旧库这里设为 no-op，
     * 由 [compactAtStartup] 走「切出 WAL → 设置 → VACUUM → 切回」迁移。
     */
    private fun createSchema(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute(QUERY_AUTO_VACUUM)
            statement.execute(CREATE_RECORDS_TABLE)
            CREATE_INDEXES.forEach(statement::execute)
        }
    }

    /** 标记不可用只告警一次，避免持续写失败刷屏。 */
    private fun markUnavailable(reason: String) {
        if (available.getAndSet(false) || unavailableReason == null) {
            unavailableReason = reason
            hooks.onWarning(reason)
        }
    }

    /** 写线程异常后将尚未写入的条目从待处理计数中扣除，防止关闭等待永不返回。 */
    private fun drainPending() {
        var removed = 0
        while (queue.poll() != null) {
            removed++
        }
        pending.addAndGet(-removed)
    }

    /** 连接 URL 使用绝对路径，避免不同平台工作目录变化写到意外位置。 */
    private fun databaseUrl(): String = "jdbc:sqlite:${databasePath.toAbsolutePath()}"

    /** 取证数据库实际可能产生 WAL/共享内存辅助文件，容量上限必须把它们一并计入。 */
    private fun databaseFiles(): Sequence<Path> = sequenceOf(
        databasePath,
        databasePath.resolveSibling(databasePath.fileName.toString() + WAL_SUFFIX),
        databasePath.resolveSibling(databasePath.fileName.toString() + SHM_SUFFIX),
    ).filter(Files::exists)

    /** 参数绑定仅接受本查询内生成的 String、Long、Int 类型。 */
    private fun bindQuery(statement: PreparedStatement, index: Int, value: Any) {
        when (value) {
            is Long -> statement.setLong(index, value)
            is Int -> statement.setInt(index, value)
            is String -> statement.setString(index, value)
            else -> throw IllegalArgumentException("不支持的取证查询参数类型")
        }
    }

    /** 取证写入的载荷已由白名单策略决定，未捕获时数据库字段明确为 null。 */
    private fun bindInsert(statement: PreparedStatement, observation: PacketForensicsObservation) {
        statement.setLong(1, observation.capturedAtMs)
        statement.setString(2, observation.direction.name)
        statement.setString(3, observation.playerUuid)
        statement.setString(4, observation.playerName)
        statement.setString(5, observation.ip)
        statement.setString(6, observation.packetType)
        statement.setString(7, observation.channel)
        statement.setInt(8, observation.payload.originalLength)
        statement.setString(9, observation.payload.sha256)
        statement.setBytes(10, observation.payload.payloadBase64?.let(Base64.getDecoder()::decode))
        statement.setBoolean(11, observation.payload.payloadBase64 != null)
        statement.setBoolean(12, observation.payload.truncated)
    }

    /** 查询边界必须在 IO 前判定，避免调用者不慎发起无界或超页查询。 */
    private fun validateQuery(query: NetworkPacketQuery) {
        requireNotNull(query.sinceMs) { "取证查询必须提供起始时间" }
        requireNotNull(query.untilMs) { "取证查询必须提供结束时间" }
        require(query.sinceMs <= query.untilMs) { "取证查询时间范围无效" }
        require(query.limit in MIN_PAGE_SIZE..MAX_PAGE_SIZE) { "取证查询每页最多 $MAX_PAGE_SIZE 条" }
        require((query.cursorCapturedAtMs == null) == (query.cursorId == null)) { "取证查询游标必须完整" }
    }

    private companion object {
        private const val WRITER_THREAD_NAME = "ServerProbe-Forensics-SQLite"
        private const val DEFAULT_QUEUE_CAPACITY = 8_192
        private const val DEFAULT_BATCH_SIZE = 200
        private const val DEFAULT_RETENTION_DAYS = 7
        private const val DEFAULT_MAX_DATABASE_BYTES = 1L * 1_024L * 1_024L * 1_024L
        private const val DEFAULT_IDLE_TIMEOUT_MILLIS = 5_000L
        private const val CLOSE_TIMEOUT_MILLIS = 5_000L
        private const val WRITER_POLL_MILLIS = 100L
        private const val PRUNE_INTERVAL_MILLIS = 60_000L
        private const val DESTRUCTIVE_CONFIG_GRACE_MILLIS = 10_000L
        private const val PRUNE_BATCH_SIZE = 1_000
        private const val PRUNE_EXPIRED_BATCHES = 20
        private const val IDLE_CHECKPOINT_INTERVAL_MILLIS = 5_000L
        private const val STARTUP_COMPACT_MAX_ATTEMPTS = 5
        private const val STARTUP_COMPACT_RETRY_BACKOFF_MILLIS = 2_000L
        private const val DAY_MILLIS = 24L * 60L * 60L * 1_000L
        private const val MIN_PAGE_SIZE = 1
        private const val MAX_PAGE_SIZE = 100
        private const val WAL_SUFFIX = "-wal"
        private const val SHM_SUFFIX = "-shm"
        private const val PREPARING_REASON = "取证库正在启动整理，整理完成后才会开始接收数据包"

        private const val QUERY_WAL = "PRAGMA journal_mode=WAL"
        private const val QUERY_JOURNAL_DELETE = "PRAGMA journal_mode=DELETE"
        private const val QUERY_BUSY_TIMEOUT = "PRAGMA busy_timeout=5000"
        private const val QUERY_SYNCHRONOUS = "PRAGMA synchronous=NORMAL"
        // WAL 自动 checkpoint 帧数阈值调小（默认 1000 页≈4MB），让回收节奏跟上逐包写入，
        // 避免帧在 WAL 里累积到读者众多、checkpoint 推不动的地步。
        private const val QUERY_WAL_AUTOCHECKPOINT = "PRAGMA wal_autocheckpoint=256"
        private const val QUERY_AUTO_VACUUM = "PRAGMA auto_vacuum=INCREMENTAL"
        private const val QUERY_AUTO_VACUUM_MODE = "PRAGMA auto_vacuum"
        private const val AUTO_VACUUM_NONE = 0
        private const val AUTO_VACUUM_INCREMENTAL = 2
        private const val QUERY_CHECKPOINT = "PRAGMA wal_checkpoint(TRUNCATE)"
        private const val QUERY_CHECKPOINT_PASSIVE = "PRAGMA wal_checkpoint(PASSIVE)"
        // 每次至多回收 256 个空闲页（≈1MB @4KiB 页），单步代价有界，
        // 在机械盘上以多次小步代替一次性整库重写。
        private const val QUERY_INCREMENTAL_VACUUM = "PRAGMA incremental_vacuum(256)"
        private const val QUERY_INCREMENTAL_VACUUM_ALL = "PRAGMA incremental_vacuum"
        private const val QUERY_VACUUM = "VACUUM"
        private const val QUERY_PAGE_SIZE = "PRAGMA page_size"
        private const val QUERY_PAGE_COUNT = "PRAGMA page_count"
        private const val QUERY_FREELIST_COUNT = "PRAGMA freelist_count"
        private const val QUERY_RECORD_COUNT = "SELECT COUNT(*) FROM network_packet_records"
        private const val CREATE_RECORDS_TABLE = """
            CREATE TABLE IF NOT EXISTS network_packet_records (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                captured_at_ms INTEGER NOT NULL,
                direction TEXT NOT NULL,
                player_uuid TEXT,
                player_name TEXT,
                ip TEXT,
                packet_type TEXT NOT NULL,
                channel TEXT,
                original_length INTEGER NOT NULL,
                payload_sha256 TEXT NOT NULL,
                payload BLOB,
                payload_captured INTEGER NOT NULL,
                payload_truncated INTEGER NOT NULL
            )
        """
        private val CREATE_INDEXES = listOf(
            "CREATE INDEX IF NOT EXISTS idx_packet_capture ON network_packet_records(captured_at_ms DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_packet_direction ON network_packet_records(direction, captured_at_ms DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_packet_type ON network_packet_records(packet_type, captured_at_ms DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_packet_player_uuid ON network_packet_records(player_uuid, captured_at_ms DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_packet_player_name ON network_packet_records(player_name, captured_at_ms DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_packet_ip ON network_packet_records(ip, captured_at_ms DESC, id DESC)",
        )
        private const val INSERT_SQL = """
            INSERT INTO network_packet_records (
                captured_at_ms, direction, player_uuid, player_name, ip, packet_type, channel,
                original_length, payload_sha256, payload, payload_captured, payload_truncated
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """
        // DELETE 不支持直接 LIMIT，借助 rowid 子查询分批：单批事务行数有界，
        // 避免 60 天过期数据一次性进 WAL 形成巨型事务。
        private const val DELETE_EXPIRED_SQL = """
            DELETE FROM network_packet_records WHERE rowid IN (
                SELECT rowid FROM network_packet_records WHERE captured_at_ms < ? LIMIT ?
            )
        """
        private const val DELETE_OLDEST_SQL = """
            DELETE FROM network_packet_records WHERE id IN (
                SELECT id FROM network_packet_records ORDER BY captured_at_ms ASC, id ASC LIMIT ?
            )
        """
        private const val SELECT_PREFIX = "SELECT * FROM network_packet_records WHERE"

        private fun appendOptional(sql: StringBuilder, column: String, value: String?, parameters: MutableList<Any>) {
            if (value != null) {
                sql.append(" AND ").append(column).append(" = ?")
                parameters += value
            }
        }

        private fun appendCursor(sql: StringBuilder, query: NetworkPacketQuery, parameters: MutableList<Any>) {
            val capturedAtMs = query.cursorCapturedAtMs ?: return
            val id = query.cursorId!!
            sql.append(" AND (captured_at_ms < ? OR (captured_at_ms = ? AND id < ?))")
            parameters += capturedAtMs
            parameters += capturedAtMs
            parameters += id
        }
    }
}

/**
 * 等待方按需共享下一次状态变更的信号，先订阅再复查条件，避免丢失并发完成的通知。
 * 没有等待方时只读取一次引用，入队失败的网络线程也无需获取等待方持有的锁。
 */
private class WriterProgress {
    private val next = AtomicReference<CountDownLatch?>()

    fun signal() {
        if (next.get() != null) next.getAndSet(null)?.countDown()
    }

    fun await(timeoutMillis: Long, done: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!done()) {
            val event = checkNotNull(next.updateAndGet { it ?: CountDownLatch(1) })
            if (!done() && !event.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) return done()
        }
        return true
    }
}
