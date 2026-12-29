package top.wcpe.mc.plugin.serverprobe.core.config

import taboolib.module.configuration.Configuration
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

/**
 * 生产实现：读 [ProbeConfig] 组装各 Settings。
 *
 * 除组装外还负责一件事：把磁盘上的 config.yml 重读进内存快照。
 * 起因是 TabooLib 的 Configuration 是内存视图，外部改写文件不会自动生效，
 * 而桥需要「重连前重读 token」以支持轮换自愈。
 *
 * **命名务必区分**：[BridgeConfigSource.reload] 返回的是「配置重载功能」的设置对象
 * （[ReloadSettings]，桥处理 `config_reload` 指令时用），与「从磁盘重读配置」无关；
 * 后者是本类的 [readEndpoint]，它不是接口方法，只在重连前被调用。
 *
 * 本对象无状态（每次都现读 [ProbeConfig]），故以 `object` 实现，不纳入 IOC 容器。
 */
object ProbeConfigBridgeConfigSource : BridgeConfigSource {

    /** 桥总开关；独立模式下由本地重载切换。 */
    override fun enabled(): Boolean = ProbeConfig.bridgeEnabled()

    /** Worker 反向 WS 地址；每轮重连前会经 [readEndpoint] 刷新。 */
    override fun url(): String = ProbeConfig.bridgeUrl()

    /** 实例级 token；**绝不写入日志**。 */
    override fun token(): String = ProbeConfig.bridgeToken()

    /** 实例标识；为空时由探针自行生成。 */
    override fun instance(): String = ProbeConfig.bridgeInstance()

    /** 线路治理参数（`bridge.line.*`）。 */
    override fun line(): LineSettings = LineSettings(
        readTimeoutMs = ProbeConfig.bridgeLineReadTimeoutMs(),
        writeDeadlineMs = ProbeConfig.bridgeLineWriteDeadlineMs(),
        maxInboundBytes = ProbeConfig.bridgeLineMaxInboundBytes(),
        cmdPoolSize = ProbeConfig.bridgeLineCmdPoolSize(),
        cmdQueueCapacity = ProbeConfig.bridgeLineCmdQueueCapacity(),
        eventPoolSize = ProbeConfig.bridgeLineEventPoolSize(),
        eventQueueCapacity = ProbeConfig.bridgeLineEventQueueCapacity(),
        reloadPoolSize = ProbeConfig.bridgeLineReloadPoolSize(),
        reloadQueueCapacity = ProbeConfig.bridgeLineReloadQueueCapacity(),
        bestEffortCapacity = ProbeConfig.bridgeLineBestEffortCapacity(),
        reliableCapacity = ProbeConfig.bridgeLineReliableCapacity(),
        receiptCapacity = ProbeConfig.bridgeLineReceiptCapacity(),
        receiptOfferBudgetMs = ProbeConfig.bridgeLineReceiptOfferBudgetMs(),
        spillEnabled = ProbeConfig.bridgeLineSpillEnabled(),
        spillDir = ProbeConfig.bridgeLineSpillDir(),
        spillMaxFiles = ProbeConfig.bridgeLineSpillMaxFiles(),
        spillMaxBytes = ProbeConfig.bridgeLineSpillMaxBytes(),
    )

    /** 业务命令派发参数（`bridge.dispatch.*`）。 */
    override fun dispatch(): DispatchSettings = DispatchSettings(
        timeoutMs = ProbeConfig.bridgeDispatchTimeoutMs(),
        poolSize = ProbeConfig.bridgeDispatchPoolSize(),
    )

    /** 配置重载参数（`bridge.reload.*`，含熔断段 `circuit-breaker.*`）。 */
    override fun reload(): ReloadSettings = ReloadSettings(
        timeoutMs = ProbeConfig.bridgeReloadTimeoutMs(),
        maxPathsPerRequest = ProbeConfig.bridgeReloadMaxPathsPerRequest(),
        workerPoolSize = ProbeConfig.bridgeReloadWorkerPoolSize(),
        stuckAfterMs = ProbeConfig.bridgeReloadStuckAfterMs(),
        breakerEnabled = ProbeConfig.bridgeReloadBreakerEnabled(),
        breakerFailureWindowMs = ProbeConfig.bridgeReloadBreakerFailureWindowMs(),
        breakerOpenDurationMs = ProbeConfig.bridgeReloadBreakerOpenDurationMs(),
        breakerMaxOpenDurationMs = ProbeConfig.bridgeReloadBreakerMaxOpenDurationMs(),
        breakerFailureThreshold = ProbeConfig.bridgeReloadBreakerFailureThreshold(),
        breakerMaxEntries = ProbeConfig.bridgeReloadBreakerMaxEntries(),
    )

    /** 帧分片参数（`bridge.chunk.*`）。 */
    override fun chunk(): ChunkSettings = ChunkSettings(
        enabled = ProbeConfig.bridgeChunkEnabled(),
        maxFrameBytes = ProbeConfig.bridgeChunkMaxFrameBytes(),
        maxChunksPerGroup = ProbeConfig.bridgeChunkMaxChunksPerGroup(),
    )

    /** 主题订阅参数（`bridge.subscribe.*`）。 */
    override fun subscribe(): SubscribeSettings = SubscribeSettings(
        maxTopics = ProbeConfig.bridgeSubscribeMaxTopics(),
        maxExpressionChars = ProbeConfig.bridgeSubscribeMaxExpressionChars(),
    )

    /** Provider 健康参数（`bridge.health.*`）。 */
    override fun health(): HealthSettings = HealthSettings(
        refreshIntervalMs = ProbeConfig.bridgeHealthRefreshIntervalMs(),
        healthTimeoutMs = ProbeConfig.bridgeHealthTimeoutMs(),
        quarantineMs = ProbeConfig.bridgeHealthQuarantineMs(),
        retainAfterUnregisterMs = ProbeConfig.bridgeHealthRetainAfterUnregisterMs(),
        maxEntries = ProbeConfig.bridgeHealthMaxEntries(),
        reasonMaxChars = ProbeConfig.bridgeHealthReasonMaxChars(),
        detailMaxChars = ProbeConfig.bridgeHealthDetailMaxChars(),
    )

    /** 连接自愈与心跳参数（`bridge.reconnect.*`）。 */
    override fun reconnect(): ReconnectSettings = ReconnectSettings(
        pingIntervalMs = ProbeConfig.bridgeReconnectPingIntervalMs(),
        pongTimeoutMs = ProbeConfig.bridgeReconnectPongTimeoutMs(),
        initialBackoffMs = ProbeConfig.bridgeReconnectInitialBackoffMs(),
        maxBackoffMs = ProbeConfig.bridgeReconnectMaxBackoffMs(),
        authFailedMaxBackoffMs = ProbeConfig.bridgeReconnectAuthFailedMaxBackoffMs(),
        authFailedDegradeThreshold = ProbeConfig.bridgeReconnectAuthFailedDegradeThreshold(),
        authFailedDegradedBackoffMs = ProbeConfig.bridgeReconnectAuthFailedDegradedBackoffMs(),
    )

    /** 仅重读独立模式连接凭据，不发布其它未经验证的文件变更。 */
    internal fun readEndpoint(): Pair<String, String>? = runCatching {
        val config = ProbeConfig.conf
        val file = config.file
        if (file == null) {
            // 未关联文件的自定义配置源由其自身提供刷新实现。
            config.reload()
            return null
        }
        val fresh = file.bufferedReader().use { Configuration.loadFromReader(it) }
        fresh.getString("bridge.url").orEmpty().trim() to fresh.getString("bridge.token").orEmpty().trim()
    }.onFailure {
        ProbeLogger.warn("独立桥凭据读取失败，沿用已加载配置（${it.javaClass.simpleName}）")
    }.getOrNull()
}
