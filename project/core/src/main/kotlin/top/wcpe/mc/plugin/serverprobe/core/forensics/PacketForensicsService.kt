package top.wcpe.mc.plugin.serverprobe.core.forensics

import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.submit
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkForensicsStatus
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketPage
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.nio.file.Files
import java.nio.file.Path

/**
 * 取证服务生命周期门面。
 *
 * SQLite 驱动随发行 Jar 内置；原生库加载失败允许继续启用探针，仅本服务报告不可用。
 */
@Service
class PacketForensicsService(
    private val databasePathOverride: Path? = null,
    private val retentionDaysOverride: Int? = null,
    private val maxDatabaseBytesOverride: Long? = null,
) {

    @Volatile
    private var store: PacketForensicsStore = UnavailablePacketForensicsStore("数据包取证尚未启动")

    /** 平台仅持有读取入口，已有连接与新连接共享同一份不可变策略快照。 */
    @Volatile
    private var policy = PacketCapturePolicy(emptySet(), emptySet(), 0)
    private var configured: Boolean? = null
    private var stopped = false

    fun recorder(aggregator: PacketTrafficAggregator): NettyPacketForensicsRecorder =
        NettyPacketForensicsRecorder(::enqueue, aggregator, { policy }, detailCaptureActive = ::isActive)

    /** 配置开启时启动单写 SQLite 存储；关闭时保持明确的只读不可用状态。 */
    @PostEnable
    @Synchronized
    fun start() {
        if (configured != null || stopped) return
        RuntimeConfigHooks.register(HOOK, ::reconfigure)
        // 正常启动直接读取已注入的配置。若代理装配早于配置注入，仅在后台有界等待。
        if (ProbeConfig.isInitialized()) {
            reconfigure()
        } else {
            submit(async = true) {
                if (ProbeConfig.awaitLoaded()) reconfigure()
            }
        }
    }

    /** 仅响应配置值的切换，避免无关配置重载时覆盖 /probe forensics 的临时选择。 */
    @Synchronized
    internal fun reconfigure() {
        if (stopped) return
        val enabled = ProbeConfig.networkForensicsEnabled()
        val next = PacketCapturePolicy(
            ProbeConfig.networkForensicsPayloadPacketTypes(),
            ProbeConfig.networkForensicsPayloadChannels(),
            ProbeConfig.networkForensicsMaxPayloadBytes(),
        )
        // 关闭时先切断写入。开启时先发布许可范围，不能沿用上一份宽松策略。
        if (!enabled && configured == true) closeWrites(CONFIG_DISABLED_REASON)
        policy = next
        if (enabled && configured != true) {
            enableWrites()
        } else if (!enabled && configured == null) {
            val path = databasePath()
            store = if (Files.isRegularFile(path)) {
                ReadOnlyPacketForensicsStore(createStore(readOnlyStartup = true), CONFIG_DISABLED_REASON)
            } else {
                UnavailablePacketForensicsStore(CONFIG_DISABLED_REASON)
            }
            ProbeLogger.info("数据包取证未开启(network-forensics.enabled=false)，可用 /probe forensics on 临时开启")
        }
        configured = enabled
    }

    /**
     * 运行期临时开启取证（`/probe forensics on`）。
     *
     * 默认配置下取证是关闭的——逐包明细属于**事故现场临时取证**用途，长期常开会持续
     * 消耗磁盘与 IO。运维排查时临时开启、抓够样本后 [disable] 关掉即可。
     *
     * 幂等：已开启或驱动不可用时重复调用不会重复建库（后者会如实回报不可用原因）。
     */
    @Synchronized
    fun enable(): NetworkForensicsStatus {
        if (stopped) return store.status()
        enableWrites()
        // 普通新库的整理只需毫秒级；命令本就在异步线程，给一个短确认窗口，
        // 让常见路径仍返回「已开启」。存量大库迁移超过窗口时返回 preparing，
        // 由命令层明确提示整理中，而不是谎报已开始采集。
        (store as? SqlitePacketForensicsStore)?.awaitReady(READY_CONFIRM_TIMEOUT_MILLIS)
        return store.status()
    }

    /** 仅启动写入，不在配置刷新时等待 SQLite 完成维护。 */
    private fun enableWrites() {
        if (store.isActive() || store.isPreparing()) return
        val reusable = (store as? ReadOnlyPacketForensicsStore)?.delegate as? SqlitePacketForensicsStore
        if (reusable?.reopenWrites() == true) {
            store = reusable
        } else {
            openStore()
        }
    }

    /** 运行期关闭取证（`/probe forensics off`）：停止写入，但保留已入库证据的只读查询。 */
    @Synchronized
    fun disable() {
        if (stopped) return
        closeWrites(MANUAL_DISABLED_REASON)
    }

    private fun closeWrites(reason: String) {
        val current = store
        val canServeReads = (current as? SqlitePacketForensicsStore)?.canServeReads() == true
        if (current is SqlitePacketForensicsStore) {
            current.closeWrites()
        } else if (current !is ReadOnlyPacketForensicsStore) {
            current.close()
        }
        store = when {
            current is ReadOnlyPacketForensicsStore -> current
            canServeReads -> ReadOnlyPacketForensicsStore(current, reason)
            else -> UnavailablePacketForensicsStore(reason)
        }
        ProbeLogger.info("数据包取证已关闭，已入库记录仍可查询；可用 /probe forensics on 重新开启")
    }

    /** 取证是否处于活动状态（写线程已起、启动整理完成且库可用）。 */
    fun isActive(): Boolean = store.isActive()

    /** 取证库是否仍在启动整理；命令层用它避免把整理中误报为开启成功或失败。 */
    fun isPreparing(): Boolean = store.isPreparing()

    /** 等待当前存储的一次初始化，期间不重新执行启用命令，也不改变读写模式。 */
    internal fun awaitStorageReady(timeoutMillis: Long): Boolean = when (val current = store) {
        is SqlitePacketForensicsStore -> current.awaitReady(timeoutMillis)
        is ReadOnlyPacketForensicsStore ->
            (current.delegate as? SqlitePacketForensicsStore)?.awaitReadOnlyMaintenance(timeoutMillis) == true
        else -> false
    }

    /** 建库并启动写线程；驱动或原生库失败时降级为不可用状态（不影响插件本体）。 */
    private fun openStore() {
        store = createStore(readOnlyStartup = false)
        ProbeLogger.info("数据包取证已开启，数据库 ${databasePath().fileName}")
    }

    private fun createStore(readOnlyStartup: Boolean): SqlitePacketForensicsStore = SqlitePacketForensicsStore(
        databasePath = databasePath(),
        retentionDays = retentionDaysOverride ?: ProbeConfig.networkForensicsRetentionDays(),
        maxDatabaseBytes = maxDatabaseBytesOverride ?: ProbeConfig.networkForensicsMaxTotalBytes(),
        hooks = SqlitePacketForensicsStore.Hooks(
            retentionDaysProvider = if (retentionDaysOverride == null) ProbeConfig::networkForensicsRetentionDays else null,
            maxDatabaseBytesProvider = if (maxDatabaseBytesOverride == null) ProbeConfig::networkForensicsMaxTotalBytes else null,
            startWritable = !readOnlyStartup,
            runStartupCompaction = !readOnlyStartup,
        ),
    )

    /** 平台 Netty 适配器后续调用此入口；当前核心只负责非阻塞入队语义。 */
    fun enqueue(observation: PacketForensicsObservation): Boolean = store.enqueue(observation)

    /** 与 Web 后续复用的受限查询入口。 */
    fun query(query: NetworkPacketQuery): NetworkPacketPage = store.query(query)

    /** 暴露驱动降级和队列丢弃状态。 */
    fun status(): NetworkForensicsStatus = store.status()

    /** 插件卸载时关闭写线程，避免 SQLite 句柄与后台线程泄漏。 */
    @PreDestroy
    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        RuntimeConfigHooks.unregister(HOOK)
        store.close()
        store = UnavailablePacketForensicsStore("数据包取证已停止")
    }

    /** 数据库固定在插件数据目录，避免运行期工作目录差异导致路径漂移。 */
    private fun databasePath(): Path {
        databasePathOverride?.let { return it }
        val directory = getDataFolder().toPath().resolve(DATA_DIRECTORY)
        return migrateLegacyDatabaseFile(directory, LEGACY_DATABASE_FILE, DATABASE_FILE)
    }

    private companion object {
        private const val HOOK = "network-forensics"
        private const val DATA_DIRECTORY = "data"
        private const val DATABASE_FILE = "serverprobe-store.sqlite"
        private const val LEGACY_DATABASE_FILE = "network-forensics.sqlite"
        private const val CONFIG_DISABLED_REASON = "数据包取证已由配置关闭（已入库记录仍可查询，可用 /probe forensics on 临时开启）"
        private const val MANUAL_DISABLED_REASON = "数据包取证已手动关闭（已入库记录仍可查询，可用 /probe forensics on 重新开启）"
        private const val READY_CONFIRM_TIMEOUT_MILLIS = 2_000L
    }
}

/** 关闭、禁用或驱动缺失时的空存储，实现 API 的明确降级语义。 */
private class UnavailablePacketForensicsStore(private val reason: String) : PacketForensicsStore {

    override fun enqueue(observation: PacketForensicsObservation): Boolean = false

    override fun query(query: NetworkPacketQuery): NetworkPacketPage = NetworkPacketPage.empty()

    override fun status(): NetworkForensicsStatus = NetworkForensicsStatus.builder()
        .available(false)
        .droppedRecords(0)
        .unavailableReason(reason)
        .build()

    /** 空存储永远不活动，故可安全重复 enable。 */
    override fun isActive(): Boolean = false

    override fun isPreparing(): Boolean = false

    override fun close() = Unit
}

/** 手动关闭后的只读视图：写入已停止，历史证据仍可按需查询。 */
private class ReadOnlyPacketForensicsStore(
    val delegate: PacketForensicsStore,
    private val reason: String,
) : PacketForensicsStore {

    override fun enqueue(observation: PacketForensicsObservation): Boolean = false

    override fun query(query: NetworkPacketQuery): NetworkPacketPage = delegate.query(query)

    override fun status(): NetworkForensicsStatus = NetworkForensicsStatus.builder()
        .available(false)
        .droppedRecords(delegate.status().droppedRecords)
        .unavailableReason(reason)
        .build()

    override fun isActive(): Boolean = false

    override fun isPreparing(): Boolean = false

    override fun close() = delegate.close()
}

/**
 * 旧取证库文件一次性迁移到通用库名（升版保数据）：主库连同 WAL/SHM 一起改名。
 * 目标已存在或迁移失败时保留旧文件不动（宁可孤儿文件,不可丢数据）。
 */
internal fun migrateLegacyDatabaseFile(directory: java.nio.file.Path, legacyName: String, targetName: String): java.nio.file.Path {
    val legacy = directory.resolve(legacyName)
    val target = directory.resolve(targetName)
    if (!java.nio.file.Files.isRegularFile(legacy) || java.nio.file.Files.exists(target)) {
        return target
    }
    runCatching {
        for (suffix in listOf("", "-wal", "-shm")) {
            val source = directory.resolve(legacyName + suffix)
            if (java.nio.file.Files.isRegularFile(source)) {
                java.nio.file.Files.move(source, directory.resolve(targetName + suffix))
            }
        }
    }.onFailure {
        java.util.logging.Logger.getLogger("ServerProbe").warning(
            "取证库迁移失败,本轮将新建通用库,旧文件保留:${it.message}",
        )
    }
    return target
}
