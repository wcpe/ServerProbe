package top.wcpe.mc.plugin.serverprobe.core.bridge

import top.wcpe.mc.plugin.serverprobe.api.bridge.BusinessHost
import top.wcpe.mc.plugin.serverprobe.core.bridge.chunk.FrameChunker
import top.wcpe.mc.plugin.serverprobe.core.bridge.event.BridgeEventPublisher
import top.wcpe.mc.plugin.serverprobe.core.bridge.event.BusinessEventPublisher
import top.wcpe.mc.plugin.serverprobe.core.bridge.reload.ConfigReloadCoordinator
import top.wcpe.mc.plugin.serverprobe.core.bridge.reload.ConfigReloadRoute
import top.wcpe.mc.plugin.serverprobe.core.bridge.reload.ReloadListenerSource
import top.wcpe.mc.plugin.serverprobe.core.bridge.reload.ReloadRuntime
import top.wcpe.mc.plugin.serverprobe.core.bridge.topic.TopicFilter
import top.wcpe.mc.plugin.serverprobe.core.bridge.topic.TopicSubscriptionRegistry
import top.wcpe.mc.plugin.serverprobe.core.config.BridgeConfigSource
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfigBridgeConfigSource
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.control.BridgeTarget
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneModeService
import top.wcpe.mc.plugin.serverprobe.core.control.awaitModeDecision
import top.wcpe.mc.plugin.serverprobe.core.json.Json
import top.wcpe.mc.plugin.serverprobe.core.store.InstanceId
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.io.EOFException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 插件桥反向 WS 客户端（线路治理）。
 *
 * 探针启用后主动以实例级 token 反向连入**本机 Worker** 的 `/ws/plugin-bridge`。
 * 本类只负责**连接生命周期**：
 * - 建连 / 握手 / hello / 周期性心跳 / 指数退避重连 / 停机；
 * - 把读循环收到的帧交给 [BridgeKernel]（解析与分发）；
 * - 把上行帧交给 [FrameSender]（队列、优先级、落盘）。
 *
 * 业务执行、路由匹配、事件分级都**不在本类**——这是本次重构的核心：
 * 读线程只做"读 + 转交"，任何执行都在池上发生。
 *
 * ## 线程模型
 * - `ServerProbe-Bridge`：读循环（唯一），绝不阻塞；
 * - `ServerProbe-Heartbeat`：周期 ping（不依赖读超时，忙连接也要发）；
 * - `ServerProbe-Sender`：发送循环，按优先级取帧；
 * - `ServerProbe-Spill`：落盘（仅可靠事件队列满时用）；
 * - `serverprobe-cmd/event/reload`：业务执行池，见 [BridgePools]。
 * - `serverprobe-reload-worker`：配置重载的监听器子任务池，与 `serverprobe-reload`
 *   **必须是两个池**（共用会池内自锁，见 [ReloadWorkerPool]）。
 * - `serverprobe-health` / `serverprobe-health-probe`：Provider 健康刷新，
 *   由 [ProviderHealthRegistry] 持有；桥启动时一并起、停机时与 reload 池同批 `shutdownNow`。
 *
 * ## 安全
 * token 只用于握手 query 参数，**绝不写入日志**；日志只记 host/port 与实例标识。
 */
// 函数数超阈值是**刻意的收敛结果**：本类只做"连接管理"，
// 把编解码/队列/分片/路由都推给了 FrameSender、BridgeKernel、BridgeRoutes。
// 剩下的多是小而单一的私有助手（encode/helloJson/classify/...），
// 再拆成 2~3 个类会把同一份连接状态切片共享，反而更难读，故只抑制。
@Suppress("TooManyFunctions")
@Service
class BridgeClient {

    /** 运行标志：start 置 true，stop 置 false。 */
    private val running = AtomicBoolean(false)

    /**
     * 停机标志：`stop()` 入口置位，引导线程在建资源前后各复查一次。
     *
     * 为什么要它：`stop()` 早退条件曾是“running 还是 false 就直接 return”，而装配已经挪到引导线程——
     * 于是“启用后 5s 内停机”（正好在 `awaitConnectionTarget` 里阻塞）会让 stop 立即返回，
     * 引导线程醒来后照常建池起线程，停机之后仍有四条线程与一条连接在跑，
     * `seqAllocator.shutdown()` / `spill.flush()` / 序号落盘全被跳过（下次启动序号可能重号）。
     */
    @Volatile
    private var stopping = false

    /** 引导线程引用：`stop()` 需要等它收手（有界），避免“停机后仍在装配”。 */
    @Volatile
    private var bootThread: Thread? = null

    /** 读线程。 */
    @Volatile
    private var readThread: Thread? = null

    /** 心跳线程。 */
    @Volatile
    private var heartbeatThread: Thread? = null

    /** 发送线程。 */
    @Volatile
    private var senderThread: Thread? = null

    /** 落盘线程。 */
    @Volatile
    private var spillThread: Thread? = null

    /** 当前连接。 */
    @Volatile
    private var client: MinimalWebSocketClient? = null

    /** 运行期组件（start 时创建，stop 时销毁）。 */
    @Volatile
    private var sender: FrameSender? = null

    private val playerEvents = PlayerEventRoute()

    /** 供代理端只在插件桥运行时订阅路由事件。关闭返回值可安全注销。 */
    fun observePlayerEvents(listener: (Boolean) -> Unit): AutoCloseable = playerEvents.bind(listener)

    @Volatile
    private var kernel: BridgeKernel? = null

    @Volatile
    private var pools: BridgePools? = null

    @Volatile
    private var spill: EventSpillStore? = null

    /**
     * 配置重载运行时：worker 池 + 在途表 + 熔断表，与 [pools] 的 `reload` 协调池**分离**。
     *
     * 由本类持有生命周期：桥启动时创建、停机时 `shutdownNow`（与 reload 协调池同批）。
     */
    @Volatile
    private var reloadRuntime: ReloadRuntime? = null

    /** 连接状态（批次 0 先记最小字段；批次 1 补完整重连语义）。 */
    private val link = BridgeLinkState()

    /** 上次打印的连接失败原因,用于日志限频。 */
    @Volatile
    private var lastLoggedReason: String = ""

    /** 自上次打印以来被抑制的同类日志条数。 */
    private val suppressedFailures = AtomicLong(0)

    /** 治理指令处理器注册中心。 */
    @Inject
    lateinit var commandRegistry: BridgeCommandRegistry

    /**
     * 托管模式判定服务。
     *
     * 托管模式下连接目标（endpoint / credential / instanceId）来自身份文件而非 `bridge.*` 配置，
     * 故启动时先在自己的后台线程里等它给出结论（主线程零阻塞）。单测直接构造本类时该字段未注入，
     * 访问点先判 `isInitialized`。
     */
    @Inject
    lateinit var modeService: ControlPlaneModeService

    /** 未注入模式服务时直接读取独立配置。单测可控制超时与判定完成的先后顺序。 */
    internal var modeReadiness: (Long) -> Boolean = { timeoutMs ->
        !::modeService.isInitialized || modeService.awaitReady(timeoutMs)
    }

    /** 托管目标缓存：判定落地后取一次即缓存；未判定/独立模式为 null。 */
    @Volatile
    private var managedTarget: BridgeTarget? = null

    /**
     * 托管目标提供者：默认取模式判定结论；单测可替换以验证“判定晚于启动仍能自愈”。
     *
     * 抽成可替换字段是为了能把“目标晚到”这个时序变成可验证的行为，而不依赖真实身份文件与判定线程。
     */
    internal var managedTargetProvider: () -> BridgeTarget? = {
        if (::modeService.isInitialized) modeService.bridgeTarget() else null
    }

    /** 引导在飞标志：同一时刻只允许一条引导线程；启动结束（无论成败）后复位，以便后来的人工/重连重试仍生效。 */
    @Volatile
    private var booting = false

    /** 引导标志的串行化锁。 */
    private val bootGuard = Any()

    /**
     * 上行是否可用：hello 已发出且连接仍在。
     *
     * 周期指标推送与配置状态上报以此为准：重连窗口里不推旧值，宁可少一帧也不谎报在线。
     */
    @Volatile
    private var uplinkReady = false

    /** 业务对接装配 / 派发中心。 */
    @Inject
    lateinit var businessHost: BusinessHost

    /**
     * Provider 健康状态缓存。
     *
     * 注入类型 [ProviderHealthRegistry] **未实现任何接口**，故 IoC 以自身类型暴露，按具体类型注入是
     * 正确写法（IoC 静态分析的坑在"实现了接口的类只以接口暴露"，`BusinessHost` 那类才必须按接口注入）。
     * 单测直接构造 [BridgeClient] 时该字段未注入，故所有访问点先判 `isInitialized`。
     */
    @Inject
    lateinit var healthRegistry: ProviderHealthRegistry

    /**
     * 配置重载监听器来源。
     *
     * 注入类型是 core 内部接口 [ReloadListenerSource]，实现类 [top.wcpe.mc.plugin.serverprobe.core.bridge.reload.ConfigReloadRegistryImpl]
     * 同时被 IoC 暴露为对外契约 `ConfigReloadRegistry` 与本接口——**按接口注入**，
     * 注入实现类会报 `missing-bean`。
     *
     * 单测直接构造 [BridgeClient] 时该字段未注入，故访问点先判 `isInitialized`。
     */
    @Inject
    lateinit var reloadListeners: ReloadListenerSource

    /**
     * 业务事件发布器（懒建；与连接解耦，故可安全地在桥未启动时创建）。
     *
     * `BridgeEventPublisher` 每次调用现取 [sender]/[resolveInstance]，因此重连后无需重建。
     * 桥未启动时发送器为 null，发布器按"未受理"返回 false。
     */
    private val publisher: BridgeEventPublisher by lazy {
        BridgeEventPublisher(sender = { sender }, instance = { resolveInstance() })
    }

    /**
     * 业务事件发布器（供 [BusinessEventSinkImpl] 取用）。
     *
     * 返回的是稳定实例，可安全缓存。
     */
    fun eventPublisher(): BusinessEventPublisher = publisher

    /**
     * 本实例的上行标识。
     *
     * 托管模式取身份文件里的实例标识，独立模式取 `bridge.instance`，最后兜底进程实例 ID——
     * 与 [resolveInstance] 同一口径，保证帧里的 instance 与状态上报里的值永不漂移。
     */
    val instanceId: String
        get() = resolveInstance()

    /** 上行是否可用：hello 已发出且连接未断。周期推送与状态上报的前置条件。 */
    fun isUplinkReady(): Boolean = uplinkReady && sender != null

    /**
     * 发送器状态快照（桥自身的中转指标）；未装配时返回 null。
     *
     * 供指标上报使用：把通道自己的队列深度与拒绝计数随 `metric_snapshot` 一起送上去，
     * 这样 JM 侧才有历史曲线回答“上次高峰到底堵没堵”——
     * 只靠 `bridge_status` 的瞬时值答不了这个问题。
     *
     * 读取刻意**不拿锁**：这是心跳线程每周期都调的热路径，拿锁会与发送路径争抢；
     * `sender.status()` 内部已经是一次无锁快照。
     */
    fun senderStatus(): SenderStatus? = sender?.status()

    /**
     * 当前连接态（协议的四态）。
     *
     * 判据取一个快照，避免并发下拼出"在线 + 认证失败"这种自相矛盾的组合。
     * 凭据被拒（401/403）必须与网络不可达分开：前者要求重新签发身份文件，后者等网络恢复即可。
     */
    fun connectionState(): BridgeConnectionState {
        if (uplinkReady) return BridgeConnectionState.ONLINE
        if (!running.get()) return BridgeConnectionState.DISCONNECTED
        val snapshot = link.snapshot()
        return when {
            snapshot.lastDisconnectReason == BridgeLinkState.REASON_AUTH_FAILED -> BridgeConnectionState.UNAUTHORIZED
            snapshot.state == BridgeLinkState.STATE_STOPPED -> BridgeConnectionState.DISCONNECTED
            snapshot.state == BridgeLinkState.STATE_CONNECTING && snapshot.lastDisconnectAtMs == 0L ->
                BridgeConnectionState.DISCONNECTED
            else -> BridgeConnectionState.DEGRADED
        }
    }

    /**
     * 发一帧指标/状态类上行文本（可丢）。
     *
     * 走发送器的**可丢队列**：指标是周期快照，丢一帧下一帧就补上，不值得为它落盘。
     * 返回 [UplinkOutcome] 让调用方区分"没连上"（静默跳过）与"连上了但没发出去"（告警）。
     *
     * @param json 已编码的完整帧 JSON 文本。
     */
    internal fun sendUplink(json: String): UplinkOutcome {
        if (!isUplinkReady()) return UplinkOutcome.NotConnected
        val active = sender ?: return UplinkOutcome.NotConnected
        val frame = OutboundFrame(
            type = OutboundFrame.TYPE_EVENT,
            event = UPLINK_EVENT,
            payload = json,
            priority = OutboundFrame.Priority.BEST_EFFORT_EVENT,
        )
        return when (active.submit(frame)) {
            // "被滤镜丢弃"按协议不算失败（订阅范围之外本就无需上送）。
            SubmitOutcome.QUEUED, SubmitOutcome.FILTERED_OUT -> UplinkOutcome.Sent
            SubmitOutcome.DROPPED -> UplinkOutcome.Failed("上行队列已满,本帧被丢弃")
            SubmitOutcome.REJECTED -> UplinkOutcome.Failed("上行队列拒绝接收")
            SubmitOutcome.TOO_LARGE -> UplinkOutcome.Failed("单帧过大,无法分片传输")
        }
    }

    /**
     * 可靠事件序号分配器。
     *
     * **生命周期长于桥连接**：`stop()` 不重置它——序号必须跨"桥内部重启"（配置重载、
     * 连接自愈触发的 stop/start）续接，否则一次重连就会让所有域的序号回到 1。
     * 落盘目录在 [doStart] 才知道，故在那里 [EventSeqAllocator.bind]。
     */
    val seqAllocator: EventSeqAllocator = EventSeqAllocator()

    /**
     * 主题订阅注册表（进程内**唯一**实例）。
     *
     * 生命周期刻意长于桥连接：订阅只存内存、**跨重连保留**（探针重启才清空），
     * 因此在字段初始化处创建一次，`start()`/`stop()` 都不重建。
     * 上限从 [BridgeConfigSource.subscribe] 现取，故配置重载后无需重建注册表。
     */
    private val subscriptions = TopicSubscriptionRegistry { configSource.subscribe() }

    /** 配置读取接缝：默认读 [ProbeConfigBridgeConfigSource]，单测可替换。 */
    @Volatile
    var configSource: BridgeConfigSource = ProbeConfigBridgeConfigSource

    /**
     * 启动插件桥客户端（`@PostEnable`）。
     *
     * **启用线程只做“起一条引导线程”**：判断与装配包含等模式判定（停机可取消）与失败回滚（多线程 join），
     * 放在启用线程上会直接阻塞服务器启动——项目红线是“主线程禁止阻塞 IO/长等待”。
     *
     * **整体绝不抛**：本方法由 IoC 的 `@PostEnable` 反射调用，那里只会记一行
     * `bridgeClient.start - null` 就继续往下走——异常消息会丢失、桥静默不起、
     * 而服务器照常启动，排障成本极高（E2E 曾因此整场失败而日志无有效线索）。
     * 因此引导线程里自己兜住并打印类名与堆栈前几帧，把“静默失败”变成“可诊断的降级”。
     */
    @Volatile
    private var destroyed = false

    @PostEnable
    fun start() {
        destroyed = false
        RuntimeConfigHooks.restartBridge = ::restartAfterReload
        synchronized(bootGuard) {
            // 已在引导中：重复回调不再起第二条线程
            if (booting || running.get()) {
                return
            }
            booting = true
            // 重试/重载场景：清掉上一次停机留下的标志，否则本次装配会立即自我放弃
            stopping = false
            // 订阅接线与桥开关无关。与停机解绑共用同一把锁，避免引导线程晚到又把来源接回去。
            wireSubscriptions()
            bootThread = Thread(::runBootstrap, BOOT_THREAD_NAME).apply { isDaemon = true }
            bootThread?.start()
        }
    }

    /** 引导线程独立清理启动标志，失败后允许重新启动。 */
    private fun runBootstrap() {
        try {
            runCatching { doStart() }.onFailure { e ->
                // doStart 失败时已就地回滚（running 复位 + 池/线程清理），因此这里只需把原因打出来；
                // 也正因为复位了，之后的 start()（重连/配置重载/人工重试）还能真的再试一次。
                ProbeLogger.warn("桥客户端启动失败(${e.javaClass.name}:${e.message}),已回滚本次启动,本次不建立连接")
                e.stackTrace.take(START_FAILURE_TRACE_FRAMES).forEach { ProbeLogger.warn("  at $it") }
            }
        } finally {
            // 失败也要复位：否则一次启动失败会把后续重试全部挡在门外
            synchronized(bootGuard) { booting = false }
        }
    }

    /**
     * 建立组件与线程。
     *
     * **失败时一律就地回滚**（见 [rollbackStartFailure]）后再把异常抛出去。
     * 回滚之所以不能留给外层的 `runCatching`，是因为那里只能打一行日志：
     * `running` 早已被置为 true，于是之后任何 `start()` 都直接 return，桥**永远不会自愈**
     * （只能重启服务器）；而且失败前已建好的落盘/发送/业务池无人 shutdown，线程与池一起泄漏。
     */
    // 必须广捕：失败点可能在任意一行（落盘目录不可写、线程创建失败、路由装配抛……），
    // 而回滚要对**所有**失败一视同仁地执行——漏掉一类失败就少清一类资源。
    @Suppress("TooGenericExceptionCaught")
    private fun doStart() {
        val settings = configSource
        if (!awaitConnectionTarget(settings)) return
        val target = managedTarget
        // 幂等 + 不重复启动：已有的桥不受理第二次 start（否则会两套线程抢同一条连接）。
        if (running.getAndSet(true)) return

        // 停机先到：等判定等了很久，期间插件已经被 disable——不能在这里继续建资源起线程。
        if (abortIfStopping(null, null, null, null)) {
            return
        }

        // 下面每个资源都先存到局部变量：回滚时需要拿到**已创建**的那几个，
        // 而字段赋值故意放在最后（一次性对外可见），中途失败时字段里不能出现半成品。
        var store: EventSpillStore? = null
        var frameSender: FrameSender? = null
        var bridgePools: BridgePools? = null
        var reloadPool: ReloadRuntime? = null
        try {
            val line = settings.line()
            store = if (line.spillEnabled) EventSpillStore(line).also { it.load() } else null
            //：序号状态与事件缓冲同目录、同开关（见 EventSpillStore.seqState 的说明）。
            // 绑定后立刻装载：必须在任何事件上报之前完成，否则首个事件会从兜底起点起号。
            seqAllocator.bind(store?.seqState)
            seqAllocator.load()
            // 分片需求 = 阈值与单组上限（`bridge.chunk.*`）；信封里的 instance/timestamp 不属于
            // OutboundFrame 的权威字段集，只能由装配处提供，故以供应器注入。
            val chunker = FrameChunker(settings.chunk()) { chunkEnvelope() }
            frameSender = FrameSender(line, store, chunker)
            // 主题滤镜：必须在容量判定之前（FrameSender.submit 的固定顺序，见事件主题订阅规格 §3.5）。
            frameSender.addFilter(TopicFilter(subscriptions))
            bridgePools = BridgePools(line)
            val bridgeKernel = BridgeKernel(frameSender, bridgePools)
            // 重载 worker 池与上面 BridgePools 里的 reload 协调池是**两个池**（规格 §3.1 的硬要求）。
            // 停机时与 reload 池同批 shutdownNow（在 [stop] 里）。
            reloadPool = ReloadRuntime.of(settings.reload())
            reloadRuntime = reloadPool
            registerRoutes(bridgeKernel, frameSender)
            declareCapabilities(reloadRuntime != null, healthRegistryOrNull() != null)

            spill = store
            sender = frameSender
            activatePlayerEvents(frameSender)
            pools = bridgePools
            kernel = bridgeKernel
            BridgeStatusRoute.CURRENT_POOLS = bridgePools

            // 起线程之前再复查一次：停机可能刚好发生在装配中途，此时必须整份回滚（否则停机后仍有四条线程在跑）
            if (abortIfStopping(store, frameSender, bridgePools, reloadPool)) {
                return
            }
            startThreads(line, store, frameSender, bridgeKernel)
            // Provider 健康刷新线程与桥同生命周期：桥不开时没有任何消费者，多起两条线程只是白烧 CPU
            // （且会进第三方 health()）。start/stop 均幂等。
            healthRegistryOrNull()?.start()
        } catch (failure: Throwable) {
            // 回滚后重抛：异常照旧交给 [start] 打印（那里才有“堆栈前几帧”的排障约定），
            // 但现场已经被收拾干净，不存在“跑着一半就是好不了”的状态。
            rollbackStartFailure(store, frameSender, bridgePools, reloadPool)
            throw failure
        }
        val authority = if (target != null) BridgeEndpoint.redact(target.endpoint) else safeAuthority(settings.url())
        val driver = if (target != null) "托管模式(身份文件驱动)" else "独立模式(bridge.* 配置驱动)"
        ProbeLogger.info("插件桥反向 WS 客户端已启动,$driver,目标 $authority")
    }

    /**
     * 按**实际接线情况**声明能力：只声明真的能处理的，避免面板下发后才发现不支持。
     *
     * @param hasReload 配置重载路由是否真的挂上了（依赖可选注入项）。
     * @param hasHealth 健康状态路由是否真的挂上了（依赖可选注入项）。
     */
    private fun declareCapabilities(hasReload: Boolean, hasHealth: Boolean) {
        // 分片能力（分片规格 §3.6）：对端据此决定是否下发需要分片的大数据请求。
        BridgeCapabilities.addCapability(BridgeCapabilities.CAP_CHUNK)
        // 主题订阅能力：对端据此判断可否下发 `core.subscribe`。
        BridgeCapabilities.addCapability(BridgeCapabilities.CAP_TOPIC)
        if (hasReload) {
            BridgeCapabilities.addCapability(BridgeCapabilities.CAP_CONFIG_RELOAD)
        }
        if (hasHealth) {
            BridgeCapabilities.addCapability(BridgeCapabilities.CAP_BUSINESS_STATUS)
        }
    }

    /**
     * 停机先到时放弃本次装配（在建资源前后各查一次）。
     *
     * 两个时机的区别：建资源前什么也没建，只需复位运行标志；建完资源后必须整份回滚，
     * 否则停机后仍会留着池与半建好的句柄。
     *
     * @param store 已建的落盘队列（未建传 null）。
     * @param frameSender 已建的发送器（未建传 null）。
     * @param bridgePools 已建的业务池（未建传 null）。
     * @param reloadPool 已建的重载池（未建传 null）。
     * @return true 表示已收到停机指令，调用方应立即返回。
     */
    private fun abortIfStopping(
        store: EventSpillStore?,
        frameSender: FrameSender?,
        bridgePools: BridgePools?,
        reloadPool: ReloadRuntime?,
    ): Boolean {
        if (!stopping) {
            return false
        }
        if (listOfNotNull(store, frameSender, bridgePools, reloadPool).isNotEmpty()) {
            rollbackStartFailure(store, frameSender, bridgePools, reloadPool)
        } else {
            running.set(false)
        }
        ProbeLogger.info("桥装配期间已收到停机指令，放弃本次启动（不建资源、不起线程）")
        return true
    }

    /**
     * 启动中途失败后的回滚：复位 `running`、解绑全局指针、停已起线程、关已建池。
     *
     * ## 为什么不能交给 [stop]
     * [stop] 是**运维停机协议**：它按“停读 → 业务池优雅停并等终止 → drain 队列 → flush 落盘”
     * 的顺序执行，每步都有秒级预算。启动失败时这些队列里根本没有在途流量（线程才刚起、连接还没建），
     * 走那套协议只会把一次启动失败拖成十几秒的主线程停顿，而主线程正是 `@PostEnable` 的调用线程。
     * 故这里一律 `shutdownNow`：唯一目的就是**不留线程、不留池、不留全局指针**。
     *
     * ## 为什么不回滚 `BridgeCapabilities`
     * 那是**进程级**、只增不删的能力声明（没有移除 API），且必须在起线程前声明：
     * `hello` 一连上就读它。声明为已失败的那次启动服务的是“下一次成功启动”，语义上不会错。
     */
    private fun rollbackStartFailure(
        store: EventSpillStore?,
        frameSender: FrameSender?,
        bridgePools: BridgePools?,
        reloadPool: ReloadRuntime?,
    ) {
        // ① **先**复位运行标志：各循环（runLoop/heartbeatLoop/readLoop）的条件都是它，
        //    置 false 后它们做完本轮就退出；晚置一步就是“回滚完还有线程在往外发帧”。
        running.set(false)
        // ② 解绑全局指针：`bridge_status` 读 `CURRENT_POOLS`，残留会让它对着已关的池报数；
        //    字段置空则让 publisher/submit 路径自然降级为“未受理”，而不是对着半成品发。
        BridgeStatusRoute.CURRENT_POOLS = null
        spill = null
        deactivatePlayerEvents()
        sender = null
        pools = null
        kernel = null
        reloadRuntime = null
        // ③ health 是最后一步启动的，最可能已起来；stop() 幂等且顺带把它自己的 running 复位
        //    （否则它也会卡在“已启动”而永不刷新）。
        runCatching { healthRegistryOrNull()?.stop() }
        // ④ 停线程：interrupt + 有界 join。它们都是 daemon，join 超时也不会阻止 JVM 退出，
        //    但必须留痕——“桥没起来却仍有后台线程在跑”是最难查的一类残留。
        listOf(readThread, senderThread, heartbeatThread, spillThread).forEach { worker ->
            if (worker == null) return@forEach
            runCatching { worker.interrupt() }
            runCatching { worker.join(START_ROLLBACK_JOIN_MS) }
            if (worker.isAlive) {
                ProbeLogger.warn(
                    "桥启动回滚后线程未退出:${worker.name}(daemon,会在其阻塞调用超时后自行结束)",
                )
            }
        }
        if (readThread?.isAlive != true) readThread = null
        senderThread = null
        heartbeatThread = null
        spillThread = null
        // ⑤ 关已创建的池与队列（反序：最新建的先关）。
        runCatching { reloadPool?.shutdownNow() }
        runCatching { bridgePools?.shutdownNow() }
        runCatching { frameSender?.shutdown() }
        runCatching { store?.shutdown() }
        // seqAllocator 刻意**不** shutdown：它长于桥连接，重启后续接靠的就是它的内存状态；
        // 它也不持有线程，留着不会泄漏。
        ProbeLogger.info("桥启动失败已回滚：运行标志复位、已建池与线程均已停止，下次 start() 可重新尝试")
    }

    /**
     * 停止插件桥客户端（停机协议，见线路治理规格 §6.1）。
     *
     * ## 顺序（不可交换）
     * 1. **停读** —— 关连接，不再有新命令进来；
     * 2. **停业务池并等终止** —— 在途命令跑完，它们还要发回执；
     * 3. **drain 发送队列** —— 把已入队的回执/事件真正写出去；
     * 4. **flush 落盘** —— 停机前一刻被受理的可靠事件必须先落盘；
     * 5. **停落盘线程**；
     * 6. **最后写序号状态** —— 它必须看到全部已分配的号（包括第 2 步那批在途任务刚分配的）。
     *
     * ## 为什么不能先把 sender/spill 停了
     * 之前实际执行的是 `sender.shutdown()` → `spill.shutdown()` → `seqAllocator.shutdown()`
     * → `pools.shutdown()`，与本注释写的顺序**完全相反**，造成三处丢数据：
     * - 在途命令的回执无处可发（`sendReceipt` 阻塞等容量必超时后丢弃）；
     * - 落盘待写队列不 drain、不 fsync，已受理的可靠事件静默消失；
     * - 序号状态早于业务静默落盘，之后分配的号不再持久化 → 重启后**重号**。
     *
     * 重载池与 health 仍用 `shutdownNow`：它们的任务会回调第三方插件，
     * 而那些插件可能已在自身 `onDisable` 里关掉资源，继续跑只会读到坏状态。
     */
    @PreDestroy
    fun stop() {
        destroyed = true
        RuntimeConfigHooks.restartBridge = null
        shutdownConnection()
    }

    /** 配置命令已在后台串行执行，复用完整的排空和停机顺序，绝不从桥命令池内等待自身。 */
    private fun restartAfterReload() {
        if (destroyed) return
        check(!booting) { "插件桥仍在启动" }
        if (currentManagedTarget() == null && configSource.enabled()) {
            require(configSource.url().isNotBlank() && configSource.token().isNotBlank())
        }
        shutdownConnection()
        check(readThread?.isAlive != true) { "旧桥读线程尚未退出" }
        synchronized(bootGuard) {
            if (destroyed) return
            stopping = false
            booting = true
            bootThread = Thread.currentThread()
            wireSubscriptions()
        }
        try {
            doStart()
        } finally {
            synchronized(bootGuard) {
                booting = false
                bootThread = null
            }
        }
    }

    private fun shutdownConnection() {
        val worker = synchronized(bootGuard) {
            stopping = true
            BridgeCapabilities.setSubscriptionSource(null)
            // 尚未装配时主动唤醒模式判定等待。已开始装配则让它按停机标志回滚，避免中断落盘。
            if (!running.get()) bootThread?.interrupt()
            bootThread
        }
        // 引导线程退出前也要获取 bootGuard，不能持锁等待。
        runCatching { worker?.join(BOOT_STOP_JOIN_MS) }
        if (!running.getAndSet(false)) return
        uplinkReady = false
        // ① 停读：不再有新命令进来。
        runCatching { client?.close() }
        client = null
        readThread?.interrupt()
        runCatching { readThread?.join(JOIN_TIMEOUT_MS) }
        // ② 业务池优雅停 + 等终止：在途命令还需要发回执。
        //    重载/health 用 shutdownNow（理由见 KDoc）。
        reloadRuntime?.shutdownNow()
        reloadRuntime = null
        healthRegistryOrNull()?.stop()
        pools?.shutdown()
        val poolsDrained = pools?.awaitTermination(POOL_DRAIN_BUDGET_MS) ?: true
        if (!poolsDrained) {
            ProbeLogger.warn("桥业务池未在 ${POOL_DRAIN_BUDGET_MS}ms 内结束,停机继续(其回执将无法送达)")
        }
        // ③ drain 发送队列：把已入队的回执/事件真正写出去。
        sender?.let { s ->
            if (!s.shutdownAfterDrain(SENDER_DRAIN_BUDGET_MS)) {
                ProbeLogger.warn("桥发送队列未完全排空,剩余帧随停机丢弃")
            }
        }
        runCatching { senderThread?.join(JOIN_TIMEOUT_MS) }
        // ④ flush 落盘：停机前一刻被受理的可靠事件必须先落盘（shutdown 不会 drain）。
        spill?.flush()
        // ⑤ 停落盘线程。
        spill?.shutdown()
        runCatching { spillThread?.join(JOIN_TIMEOUT_MS) }
        // ⑥ 最后写序号状态：它必须看到全部已分配的号。
        //    （正常停机把"未落盘的号段"刷进 seq.state，抹平崩溃才会有的续接缺口。）
        seqAllocator.shutdown()
        runCatching { heartbeatThread?.interrupt() }
        runCatching { heartbeatThread?.join(JOIN_TIMEOUT_MS) }
        if (readThread?.isAlive != true) readThread = null
        senderThread = null
        spillThread = null
        heartbeatThread = null
        kernel = null
        deactivatePlayerEvents()
        sender = null
        spill = null
        pools = null
        BridgeStatusRoute.CURRENT_POOLS = null
        ProbeLogger.info("插件桥反向 WS 客户端已停止")
    }

    /**
     * 上报一个玩家事件（可丢）。
     *
     * 未连接或队列满时**静默丢弃**（玩家事件是实时增量，漏一两条由后续事件与名册重置自愈）。
     * 绝不抛、可在任意线程调用（含主线程）。
     */
    fun emitPlayerEvent(eventType: String, fields: Map<String, String>) {
        playerEvents.emit(eventType, fields)
    }

    private fun activatePlayerEvents(output: FrameSender) {
        val instance = resolveInstance()
        playerEvents.publish { type, fields ->
            output.submit(
                OutboundFrame(
                    type = OutboundFrame.TYPE_EVENT,
                    event = type,
                    payload = BridgeEventFrames.playerEventJson(instance, type, fields),
                    priority = OutboundFrame.Priority.BEST_EFFORT_EVENT,
                ),
            )
        }
    }

    private fun deactivatePlayerEvents() {
        runCatching { playerEvents.publish(null) }
            .onFailure { ProbeLogger.warn("注销玩家路由监听失败（${it.javaClass.simpleName}）") }
    }

    /**
     * 上报一个业务域事件（**不可丢**）。
     *
     * 与玩家事件同走 `event` 帧，但带顶层 `domain` + `dedupKey`，Worker 按
     * `(domain, dedupKey)` 幂等落库。队列满时落盘兜底，重连后回放（至少一次）。
     *
     * 保留本方法是为了**调用方兼容**（平台模块与 E2E harness 仍按三参调用）；
     * 它等价于"未声明主题的可靠事件"。需要带主题或需要拿到受理结果时，走
     * `ServerProbeAPI.eventSink()`（`emit` / `emitReliable`）。
     *
     * @param domain 业务域。
     * @param dedupKey 去重键；空串会被可靠通道拒绝（见 `BusinessEventSink.emitReliable`）。
     * @param fields 结构化字段。
     */
    fun emitBusinessEvent(domain: String, dedupKey: String, fields: Map<String, String>) {
        if (domain.isEmpty()) return
        // 主题一次算出：payload 与帧字段共用同一个值（未声明主题即 null）。
        val topic: String? = null
        val frame = OutboundFrame(
            type = OutboundFrame.TYPE_EVENT,
            event = "${domain}_change",
            domain = domain,
            payload = BridgeEventFrames.businessEventJson(resolveInstance(), domain, dedupKey, topic, fields),
            priority = OutboundFrame.Priority.RELIABLE_EVENT,
            topic = topic,
        )
        sender?.submit(frame)
    }

    /**
     * 注册全部下行路由（序位见线路治理规格的 order 表）。
     *
     * @param frameSender 本次启动新建的发送器。**必须显式传入**：`sender` 字段要到
     *   [doStart] 后段才赋值，此处若走 `requireSender()` 会抛"发送器尚未初始化"，
     *   而该异常会被 IoC 的 `@PostEnable` 兜住并只记一行 WARN —— 表现为桥整个没起来、
     *   日志里却只有一句 `bridgeClient.start - null`（曾因此让 E2E 静默失败）。
     */
    private fun registerRoutes(bridgeKernel: BridgeKernel, frameSender: FrameSender) {
        bridgeKernel.addRoute(ManifestRoute { businessHost })
        // 序位 100：配置重载，跑在 reload **协调池**上（子任务另走 reload-worker 池）。
        // 监听器来源未注入（单测直接构造本类）时跳过，其余路由照常工作。
        reloadListenersOrNull()?.let { bridgeKernel.addRoute(ConfigReloadRoute(newCoordinator(it))) }
        bridgeKernel.addRoute(
            BridgeStatusRoute(frameSender, bridgeKernel, topics = ::currentTopics) { link.snapshot() },
        )
        // 序位 110：`config_reload`(100) 之后、`subscribe`(120) 与 `bridge_status`(130) 之前。
        // 只读健康缓存，绝不在命令线程上调 Provider。注册表未注入（单测直接构造本类）时跳过。
        healthRegistryOrNull()?.let { bridgeKernel.addRoute(BusinessStatusRoute(it)) }
        // 序位 120：早于 `bridge_status`(130) 与业务域兜底(500)，且只认领 core.subscribe/unsubscribe。
        bridgeKernel.addRoute(SubscribeRoute(subscriptions))
        bridgeKernel.addRoute(BusinessDomainRoute { businessHost })
        // core 内置动作（metrics_now / config_push）先于平台治理执行器：它们不需要平台 API，
        // 未注册时返回 null，自然回落到平台执行器（独立探针收到这类指令仍是"未实现"回执）。
        bridgeKernel.addRoute(
            GovernanceRoute(registry = { commandRegistry.handler }, coreAction = commandRegistry::dispatchCoreAction),
        )
    }

    /** 取健康注册表；未注入（单测直接构造本类）时返回 null。 */
    private fun healthRegistryOrNull(): ProviderHealthRegistry? =
        if (::healthRegistry.isInitialized) healthRegistry else null

    /** 取重载监听器来源；未注入（单测直接构造本类）时返回 null。 */
    private fun reloadListenersOrNull(): ReloadListenerSource? =
        if (::reloadListeners.isInitialized) reloadListeners else null

    /**
     * 组装重载编排器。
     *
     * 阈值取 [configSource] 的 `bridge.reload.*`（**不直读 `ProbeConfig`**）；其中 `timeout-ms`
     * 与 `max-paths-per-request` 每次请求现读，而 `stuck-after-ms` 与熔断五项在 [ReloadRuntime.of]
     * 里**启动时固化**——它们是在途表与熔断表的构造参数，运行期变更需重连或重启才生效。
     */
    private fun newCoordinator(source: ReloadListenerSource): ConfigReloadCoordinator = ConfigReloadCoordinator(
        runtime = requireReloadRuntime(),
        listeners = source,
        settings = { configSource.reload() },
    )

    /** 取已创建的重载运行时（仅在 start 内部使用）。 */
    private fun requireReloadRuntime(): ReloadRuntime = reloadRuntime ?: error("重载运行时尚未初始化")

    /**
     * 当前生效订阅表达式（`bridge_status.topics.expressions` 的唯一取值口）。
     *
     * 与 `hello.subscriptions` 同源：两者都调本方法，因而**必然同值**——
     * 各自拼装会漂移，而这正是 JM 用来判断"探针是否仍在用旧订阅"的依据。
     */
    private fun currentTopics(): List<String> = subscriptions.snapshot().toList()

    /**
     * 接线订阅来源：`hello.subscriptions` 读它，`bridge_status` 也读同一份注册表。
     *
     * 见事件主题订阅规格 §3.8 的接线义务；漏接的表现是 `hello.subscriptions` 恒为空数组
     * 而实际仍有订阅，故装配单测断言"两者相等"。
     */
    private fun wireSubscriptions() {
        BridgeCapabilities.setSubscriptionSource(::currentTopics)
    }

    /** 起全部后台线程。 */
    private fun startThreads(
        line: top.wcpe.mc.plugin.serverprobe.core.config.LineSettings,
        store: EventSpillStore?,
        frameSender: FrameSender,
        bridgeKernel: BridgeKernel,
    ) {
        readThread = daemon("ServerProbe-Bridge") { runLoop(line, bridgeKernel) }
        senderThread = daemon("ServerProbe-Sender") { frameSender.runLoop() }
        heartbeatThread = daemon("ServerProbe-Heartbeat") { heartbeatLoop() }
        if (store != null) {
            spillThread = daemon("ServerProbe-Spill") { store.drainLoop() }
        }
    }

    /** 创建并启动一个守护线程。 */
    private fun daemon(name: String, body: () -> Unit): Thread =
        Thread(body, name).apply {
            isDaemon = true
            start()
        }

    /**
     * 连接-读-重连主循环。
     *
     * 每轮：重读配置 → 建连 → 握手 → 发 hello → 读循环 → 断开后退避重连。
     * 整体不抛：任何异常都只降级重连（探针不成事故源）。
     */
    // 连接/握手/读全过程必须广捕兜底:任何异常都只降级重连、绝不让后台线程挂掉(桥的韧性设计)。
    @Suppress("TooGenericExceptionCaught")
    private fun runLoop(line: top.wcpe.mc.plugin.serverprobe.core.config.LineSettings, bridgeKernel: BridgeKernel) {
        var backoff = ReconnectBackoff.initial(configSource.reconnect())
        while (running.get()) {
            val endpoint = resolveEndpoint(backoff)
            // 本次尝试前的“最近连上时刻”：结束后若变大，说明真的连上过
            val connectedAtAttemptStart = link.snapshot().lastConnectedAtMs
            if (endpoint != null) {
                try {
                    connectAndRead(line, bridgeKernel, endpoint)
                } catch (e: EOFException) {
                    link.markDisconnected(BridgeLinkState.REASON_PEER_CLOSED, e.message ?: "", backoff)
                    logConnectFailure(BridgeLinkState.REASON_PEER_CLOSED, e.message ?: "对端关闭")
                } catch (e: Exception) {
                    val reason = classify(e)
                    link.markDisconnected(reason, e.message ?: "", backoff)
                    logConnectFailure(reason, e.message ?: e.javaClass.simpleName)
                } finally {
                    uplinkReady = false
                    frameSenderOrNull()?.detach()
                    runCatching { client?.close() }
                    client = null
                }
            }
            if (!running.get()) break
            // 连上过就复位？不够：对端可能“接受 WS 后立刻关闭”，那样每轮都会把退避拉回初始值，
            // 变成恒定 1s 的热重连。只在“本次连接存活过门槛时长”后才复位。
            val afterAttempt = link.snapshot()
            val stableMs = if (afterAttempt.lastConnectedAtMs > connectedAtAttemptStart) {
                System.currentTimeMillis() - afterAttempt.lastConnectedAtMs
            } else {
                -1L
            }
            if (stableMs >= ReconnectBackoff.stableThresholdMs(configSource.reconnect())) {
                backoff = ReconnectBackoff.initial(configSource.reconnect())
            }
            backoff = sleepBackoff(backoff)
        }
    }

    /**
     * 解析本轮连接目标。
     *
     * 独立模式每轮重读本地凭据，托管模式使用已判定的身份。未配置时由调用方退避后重试。
     *
     * @param backoff 本次断开记录的退避时长（仅用于状态快照）。
     * @return 连接目标；未配置时返回 null。
     */
    private fun resolveEndpoint(backoff: Long): ConnectionEndpoint? {
        val managed = currentManagedTarget()
        // 独立桥只读本轮连接所需的两项，重连不得清空共享配置或绕过热重载改变运行模式。
        val local = if (managed == null && configSource === ProbeConfigBridgeConfigSource) {
            ProbeConfigBridgeConfigSource.readEndpoint()
        } else null
        val url = managed?.endpoint ?: configSource.url()
        // 凭据可独立轮换。只有经过正式重载的目标才可以接收它。
        val token = managed?.credential ?: local?.takeIf { it.first == url }?.second ?: configSource.token()
        if (url.isEmpty() || token.isEmpty()) {
            link.markDisconnected(BridgeLinkState.REASON_CONFIG_EMPTY, "连接目标或凭据未配置", backoff)
            return null
        }
        return ConnectionEndpoint(url, token, resolveInstance())
    }

    /**
     * 单次连接尝试：建连 → 握手 → hello → 读循环。
     *
     * 断开与退避由 [runLoop] 统一处置：本方法只负责"这一次连接活到它断开为止"。
     */
    private fun connectAndRead(
        line: top.wcpe.mc.plugin.serverprobe.core.config.LineSettings,
        bridgeKernel: BridgeKernel,
        endpoint: ConnectionEndpoint,
    ) {
        link.markConnecting()
        val target = buildTargetUri(endpoint.url, endpoint.token, endpoint.instance)
        val ws = MinimalWebSocketClient(
            uri = target,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = line.readTimeoutMs.toInt(),
            writeDeadlineMs = line.writeDeadlineMs,
            maxInboundBytes = line.maxInboundBytes,
        )
        ws.connect()
        client = ws
        onConnected(ws, frameSenderOrNull())
        readLoop(ws, bridgeKernel)
    }

    /** 连接建立后的初始上行：hello + connected 事件。 */
    private fun onConnected(ws: MinimalWebSocketClient, sender: FrameSender?) {
        val instance = resolveInstance()
        // 顺序敏感：hello 必须最先发出，其余上行（周期指标推送）排在它之后，否则对端会先收到
        // metric_snapshot 再收到 hello，把首帧当成"未知实例"的数据。
        ws.sendText(helloJson(instance))
        // 启动期积压的控制面事件（如身份迁移回显）在此集中补发。
        ControlPlaneUplink.flush(ws, instance)
        link.markConnected()
        sender?.attach(ws)
        uplinkReady = true
        // 重连后把落盘未确认的可靠事件回放出去。
        spill?.resetReplay()
        sender?.replaySpill()
    }

    /**
     * 读循环：阻塞读 → 交给内核 → **每次迭代**检查写侧 watchdog 与心跳。
     *
     * 写侧检查必须每次都做（读到帧后 + 读超时后），否则"对端持续下行但停止读取"
     * 这个最真实的拥塞形态永远检测不到。
     */
    @Suppress("SwallowedException")
    private fun readLoop(
        ws: MinimalWebSocketClient,
        bridgeKernel: BridgeKernel,
    ) {
        // 每次进读循环重读，重载 pongTimeout 后下一轮即生效（不缓存到字段，避免重载后不更新）。
        val pongTimeout = configSource.reconnect().pongTimeoutMs
        while (running.get()) {
            try {
                val msg = ws.readMessage()
                if (checkLinkHealth(ws, pongTimeout)) return
                bridgeKernel.onFrame(msg)
            } catch (e: FrameTooLargeException) {
                bridgeKernel.onInboundTooLarge(e.payloadSkipped)
                if (!e.payloadSkipped) throw e
                if (checkLinkHealth(ws, pongTimeout)) return
            } catch (_: java.net.SocketTimeoutException) {
                // 读超时是预期的心跳节拍，不是错误：只借它驱动一次链路健康检查。
                if (checkLinkHealth(ws, pongTimeout)) return
            }
        }
    }

    /**
     * 检查写侧 watchdog 与心跳；返回 true 表示连接已不可用、应退出读循环。
     *
     * **每次读循环迭代都要调用**（读到帧后 + 读超时后）：
     * - 写侧：只在一处检查会漏掉"对端持续下行但停止读取"；
     * - 心跳：只在一处检查会漏掉"持续有下行流量、但 pong 从不来"。
     */
    private fun checkLinkHealth(ws: MinimalWebSocketClient, pongTimeoutMs: Long): Boolean {
        if (ws.checkWriteDeadline()) return true
        val now = System.currentTimeMillis()
        if (ws.isHeartbeatTimedOut(now, pongTimeoutMs)) {
            throw HeartbeatTimeout("已发出 ping 但 ${pongTimeoutMs}ms 内未收到 pong")
        }
        return false
    }

    /**
     * 周期心跳：**不依赖读超时**，直接向连接发 ping 控制帧。
     *
     * 必须走 `ws.sendPing()` 而不是经发送器提交文本帧：只有前者会记录 `lastPingSentAtMs`，
     * 而心跳判定依赖该时间戳做门控。旧实现只在读超时时发 ping，忙连接（持续有下行流量）
     * 永远不读超时 → 从不发 ping → 对端没机会回 pong → 被误判心跳超时、周期性假重连。
     */
    private fun heartbeatLoop() {
        val interval = configSource.reconnect().pingIntervalMs.coerceAtLeast(MIN_PING_INTERVAL_MS)
        while (running.get()) {
            runCatching { Thread.sleep(interval) }
                .onFailure {
                    Thread.currentThread().interrupt()
                    return
                }
            if (!running.get()) return
            val ws = client ?: continue
            runCatching { ws.sendPing() }
                .onFailure { ProbeLogger.debug("桥心跳 ping 发送失败:${it.javaClass.simpleName}") }
        }
    }

    /**
     * 退避休眠；返回下一轮退避值。
     *
     * 三条策略：
     * - 常规：指数翻倍，封顶 `maxBackoffMs`；
     * - **认证失败**：封顶 `authFailedMaxBackoffMs`（比常规小），因为 token 轮换后应尽快恢复；
     * - **连续认证失败超过阈值**：降频到 `authFailedDegradedBackoffMs`，避免对一个明确无效的
     *   凭据持续冲击（同时保留恢复可能，不是彻底放弃）。
     *
     * 成功连着时由 [BridgeLinkState.markConnected] 清零 `consecutiveFailures`，退避自动恢复常规节奏。
     *
     * 退避值的夹取（下界防紧循环、封顶防无限增长）与“下一轮取值”收口在 [ReconnectBackoff]，
     * 本方法只负责“睡一下 + 取下一个值”。
     */
    private fun sleepBackoff(current: Long): Long {
        val reconnect = configSource.reconnect()
        // 先算“本次实际休眠值”（只做下界夹取），睡它，再用它推算下一轮——
        // 这样降频值（如认证失败 60s）不会被上界夹回 30s，快照里的 currentBackoffMs 也与实际休眠一致。
        val wait = ReconnectBackoff.waitMs(current)
        runCatching { Thread.sleep(wait) }
        return ReconnectBackoff.next(wait, link.snapshot(), reconnect)
    }

    /**
     * 记录连接类日志，并对同一原因做限频。
     *
     * Worker 长期不可达时，每次重连都打 WARN 会把日志刷爆；同一原因连续出现时只在首条 WARN，
     * 其后降为 DEBUG；原因变化或连接成功时重置。恢复为 WARN 时带上"期间已抑制 N 条"。
     */
    private fun logConnectFailure(reason: String, detail: String) {
        val suppressed = if (reason == lastLoggedReason) {
            suppressedFailures.incrementAndGet()
            return
        } else {
            val previous = suppressedFailures.getAndSet(0)
            lastLoggedReason = reason
            previous
        }
        val suffix = if (suppressed > 0) "（此前已抑制 $suppressed 条同类日志）" else ""
        ProbeLogger.warn("插件桥连接异常（$reason）,将重连:$detail$suffix")
    }

    /** 断开原因归类（据握手状态码精确区分认证失败与服务不可用）。 */
    private fun classify(e: Throwable): String = when (e) {
        is BridgeHandshakeException -> if (e.statusCode in AUTH_FAILED_CODES) {
            BridgeLinkState.REASON_AUTH_FAILED
        } else {
            BridgeLinkState.REASON_UNREACHABLE
        }
        is HeartbeatTimeout -> BridgeLinkState.REASON_HEARTBEAT_TIMEOUT
        is java.net.ConnectException, is java.net.UnknownHostException -> BridgeLinkState.REASON_UNREACHABLE
        is java.net.SocketTimeoutException -> BridgeLinkState.REASON_UNREACHABLE
        is EOFException -> BridgeLinkState.REASON_PEER_CLOSED
        else -> BridgeLinkState.REASON_UNKNOWN
    }

    /**
     * 构造握手目标 URI，**对 query 参数做编码**。
     *
     * 安全要点：token 是凭据，含 `&`/`#`/空格时若不编码，会污染 query 并在
     * `URISyntaxException` 的消息里泄漏。这里用 7 参构造 + 显式编码规避。
     *
     * 【为什么不直接用 URI.base.host】`java.net.URI` 只对 RFC 2396 的「服务器型」scheme
     * 白名单（http/https/ftp 等）填充 host；`ws` / `wss` 不在其列，
     * `URI("ws://127.0.0.1:9102/x").host` 返回 **null**。若照抄 base.host，
     * 构造出的握手 URI 就是 `ws:null:9102/...`（真机复现：日志打印 `目标 null:80`）。
     * 这里改为手工切出 authority 再拼装，绕开该白名单。
     *
     * @throws java.net.URISyntaxException 地址非法（上层会兜住并归为不可达）。
     */
    internal fun buildTargetUri(url: String, token: String, instance: String): URI =
        BridgeEndpointUris.buildTargetUri(url, token, instance)

    private fun frameSenderOrNull(): FrameSender? = sender

    /** 解析实例标识：托管模式取身份文件，其余取配置，最后兜底进程实例 ID。 */
    private fun resolveInstance(): String {
        // 托管模式下身份文件里的实例标识权威（它就是控制面认的号）；独立模式沿用 bridge.instance。
        currentManagedTarget()?.instanceId?.takeIf { it.isNotEmpty() }?.let { return it }
        val configured = configSource.instance()
        return if (configured.isNotEmpty()) configured else InstanceId.resolve(null)
    }

    /**
     * 所有托管能力与连接目标必须依据同一次判定。即使本地残留完整配置，也不能在判定
     * 超时后先连接旧地址，否则稍后启用的托管能力可能被挂到该连接上。
     * 仅在引导线程等待，停止时由 stop 中断。
     */
    private fun awaitConnectionTarget(settings: BridgeConfigSource): Boolean {
        if (!awaitModeDecision(modeReadiness) { stopping }) return false
        managedTarget = managedTargetProvider()
        if (managedTarget != null) return true
        if (!settings.enabled()) {
            ProbeLogger.info("插件桥未开启(bridge.enabled=false),已跳过反向 WS 连接")
            return false
        }
        if (settings.url().isEmpty() || settings.token().isEmpty()) {
            ProbeLogger.warn("插件桥已开启但 bridge.url 或 bridge.token 为空,已跳过(请检查控制面下发的探针配置)")
            return false
        }
        return true
    }

    /** 当前托管目标，未缓存时重新读取，独立模式不缓存空值。 */
    internal fun currentManagedTarget(): BridgeTarget? {
        managedTarget?.let { return it }
        val resolved = runCatching { managedTargetProvider() }.getOrNull() ?: return null
        managedTarget = resolved
        return resolved
    }

    /**
     * 构造 hello 帧。
     *
     * `subscriptions` 取自 [BridgeCapabilities]（与 `bridge_status.topics.expressions` 同源）：
     * 让 JM 在连上瞬间就能发现"探针仍在用旧订阅"并重下发，不必先发一条 `bridge_status`。
     */
    private fun helloJson(instance: String): String {
        val managed = currentManagedTarget() != null
        // 帧结构的唯一真源是 [BridgeFrames.hello]：能力位（线路治理登记项 + 按模式追加的托管能力）、
        // `subscriptions` 与 `managed` 字段都在那里拼装——单测断言的因此就是生产实际走的那条路径。
        return Json.encode(
            BridgeFrames.hello(
                instance = instance,
                platform = platformName(),
                managed = managed,
                extras = BridgeFrames.HelloExtras(
                    version = BridgeCapabilities.VERSION,
                    extraCapabilities = BridgeCapabilities.snapshot().toList(),
                    subscriptions = BridgeCapabilities.subscriptions(),
                ),
            ),
        )
    }

    /** 推断平台名（不把平台 API 引到 core）。 */
    private fun platformName(): String = when {
        canLoad("org.bukkit.Bukkit") -> "bukkit"
        canLoad("net.md_5.bungee.api.ProxyServer") -> "bungee"
        else -> "unknown"
    }

    /**
     * 分片信封的公共字段（实例标识与时间戳）。
     *
     * `OutboundFrame` 的字段集是唯一权威且**不允许**为分片加字段，故这两项由装配处按片注入；
     * 分片器会把它计入信封开销测量，预算因此始终精确。
     */
    private fun chunkEnvelope(): Map<String, Any?> = linkedMapOf(
        "instance" to resolveInstance(),
        "timestamp" to System.currentTimeMillis(),
    )

    /** 类是否可加载。 */
    private fun canLoad(name: String): Boolean = runCatching { Class.forName(name, false, javaClass.classLoader) }.isSuccess

    /**
     * 从 ws URL 提取仅 host:port 的可记日志部分（去掉 query，避免 token 入日志）。
     *
     * 【为什么不直接用 URI.host】`java.net.URI` 只对 RFC 2396 的「服务器型」scheme
     * （http/https/ftp 等白名单）填充 host；`ws` / `wss` 不在其列，`URI("ws://127.0.0.1:9102/x").host`
     * 返回 null，导致日志打印成 `null:80` —— 真机排障时极易被误读成「配置没生效」。
     * 这里手工切 authority，不依赖 URI 的 scheme 白名单。
     *
     * 安全约束：只输出 host:port，**query 与 path 一律丢弃**（query 里带 token）。
     */
    internal fun safeAuthority(url: String): String = BridgeEndpointUris.safeAuthority(url)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val JOIN_TIMEOUT_MS = 3_000L

        /** 引导线程名：模式判定/装配/失败回滚全在这条 daemon 线程上，启用线程不参与。 */
        const val BOOT_THREAD_NAME = "ServerProbe-BridgeBoot"

        /** 指标/状态类上行帧的 event 名（payload 自带协议字段，此处仅供帧分类用）。 */
        private const val UPLINK_EVENT = "uplink"

        /** 停机时等待业务池跑完在途任务的预算（毫秒）。超时则继续停机并告警。 */
        private const val POOL_DRAIN_BUDGET_MS = 5_000L

        /** 停机时等待发送队列排空的预算（毫秒）。对端已死时不无限拖住停机。 */
        private const val SENDER_DRAIN_BUDGET_MS = 3_000L

        /** 心跳最小间隔:避免配置成 0/负数导致忙等。 */
        const val MIN_PING_INTERVAL_MS = 1_000L

        /** 启动失败时打印的堆栈帧数：足够定位到具体调用点，又不至于刷屏。 */
        const val START_FAILURE_TRACE_FRAMES = 8

        /** 启动回滚时逐个线程 join 的上限（毫秒）：回滚跑在主线程，不能在这里耗秒级预算。 */
        private const val START_ROLLBACK_JOIN_MS = 1_000L

        /** `stop()` 等引导线程收手的上限（毫秒）：模式判定等待可中断，装配回滚仍需有界等待。 */
        private const val BOOT_STOP_JOIN_MS = 1_000L

        /** 视为认证失败的握手状态码。 */
        val AUTH_FAILED_CODES = setOf(401, 403)

    }
}

/**
 * 一次的连接目标（URL / 凭据 / 实例标识）。
 *
 * 托管模式来自身份文件、独立模式来自 `bridge.*`，是 [BridgeClient.runLoop] 每轮现取的三件套；
 * 抽成数据类只为让"解析目标"与"拿目标去连"分开，便于各自单测与阅读。
 */
private data class ConnectionEndpoint(
    val url: String,
    val token: String,
    val instance: String,
)

/**
 * 连接状态持有者（批次 0 最小实现）。
 *
 * 用**整体替换的不可变快照**而非多个 `@Volatile` 字段：后者在 `bridge_status` 序列化时
 * 会读到撕裂组合（`state=CONNECTED` 但原因来自上一次断开）。
 */
class BridgeLinkState {

    @Volatile
    private var current: BridgeLinkSnapshot = BridgeLinkSnapshot()

    /** 当前快照。 */
    fun snapshot(): BridgeLinkSnapshot = current

    fun markConnecting() {
        current = current.copy(state = STATE_CONNECTING, currentBackoffMs = 0)
    }

    fun markConnected() {
        current = current.copy(
            connected = true,
            state = STATE_CONNECTED,
            lastConnectedAtMs = System.currentTimeMillis(),
            consecutiveFailures = 0,
            currentBackoffMs = 0,
            lastDisconnectReason = "",
            lastDisconnectDetail = "",
        )
    }

    fun markDisconnected(reason: String, detail: String, backoffMs: Long) {
        current = current.copy(
            connected = false,
            state = STATE_BACKOFF,
            reconnects = current.reconnects + 1,
            lastDisconnectReason = reason,
            lastDisconnectDetail = detail.take(MAX_DETAIL_CHARS),
            lastDisconnectAtMs = System.currentTimeMillis(),
            currentBackoffMs = backoffMs,
            consecutiveFailures = current.consecutiveFailures + 1,
        )
    }

    companion object {
        const val STATE_STOPPED = "STOPPED"
        const val STATE_CONNECTING = "CONNECTING"
        const val STATE_CONNECTED = "CONNECTED"
        const val STATE_BACKOFF = "BACKOFF"

        const val REASON_CONFIG_EMPTY = "CONFIG_EMPTY"
        const val REASON_UNREACHABLE = "UNREACHABLE"
        const val REASON_PEER_CLOSED = "PEER_CLOSED"
        const val REASON_AUTH_FAILED = "AUTH_FAILED"
        const val REASON_HEARTBEAT_TIMEOUT = "HEARTBEAT_TIMEOUT"
        const val REASON_UNKNOWN = "UNKNOWN"

        /** 断开说明长度上限（会进回执并展示）。 */
        private const val MAX_DETAIL_CHARS = 512
    }
}
