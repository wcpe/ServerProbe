package top.wcpe.mc.plugin.serverprobe.e2e

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import top.wcpe.mc.plugin.serverprobe.api.Registration
import top.wcpe.mc.plugin.serverprobe.api.ServerProbeAPI
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionRequest
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionResult
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionSpec
import top.wcpe.mc.plugin.serverprobe.api.bridge.BridgeCommandResult
import top.wcpe.mc.plugin.serverprobe.api.bridge.BusinessProvider
import top.wcpe.mc.plugin.serverprobe.api.bridge.DomainManifest
import top.wcpe.mc.plugin.serverprobe.api.bridge.LegacyBusinessProvider
import top.wcpe.mc.plugin.serverprobe.api.bridge.ProviderHealth
import top.wcpe.mc.plugin.serverprobe.api.bridge.RiskLevel
import top.wcpe.mc.plugin.serverprobe.api.reload.ConfigReloadErrorCode
import top.wcpe.mc.plugin.serverprobe.api.reload.ConfigReloadEvent
import top.wcpe.mc.plugin.serverprobe.api.reload.ConfigReloadListener
import top.wcpe.mc.plugin.serverprobe.api.reload.ConfigReloadResult
import org.bukkit.Bukkit
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.plugin.java.JavaPlugin
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import top.wcpe.mc.plugin.serverprobe.e2e.folia.E2eFoliaRegionIdAccess
import top.wcpe.mc.plugin.serverprobe.e2e.folia.FoliaRegionExports
import java.io.File
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/**
 * 判定加压后目标 region 的真实隔离证据是否成立。
 *
 * 目标自身必须相对完整窗口基线上升，target-control 差额也必须扩大；同时对照不能出现明显上升。
 * 这三项共同排除“目标没升、对照自然回落”制造的假阳性。
 */
internal fun foliaIsolationEvidencePasses(
    baselineTargetP95: Double,
    baselineControlP95: Double,
    currentTargetP95: Double,
    currentControlP95: Double,
    minimumIncrease: Double,
    maxControlDrift: Double,
): Boolean {
    val targetDelta = currentTargetP95 - baselineTargetP95
    val controlDelta = currentControlP95 - baselineControlP95
    val baselineGap = baselineTargetP95 - baselineControlP95
    val currentGap = currentTargetP95 - currentControlP95
    val gapDelta = currentGap - baselineGap
    return currentGap >= minimumIncrease &&
        targetDelta >= minimumIncrease &&
        gapDelta >= minimumIncrease &&
        controlDelta <= maxControlDrift
}

/** ServerProbe 的独立第三方 E2E 消费者，负责与 的真实判定。 */
class ServerProbeE2eHarnessPlugin : JavaPlugin(), Listener {

    private val scenario = E2eScenario.from(System.getenv(SCENARIO_ENV))
    private val completed = AtomicBoolean(false)
    private var resultWriter: ScenarioResultWriter? = null
    /** 桥业务链路的回环 fixture；与的分片 fixture 互斥，同一进程只会有一个非 null。 */
    private var bridgeFixture: ProtocolWorkerFixture? = null
    /** 帧分片的回环 fixture（独立状态机，见 ChunkFrameFixture）。 */
    private var chunkFixture: ChunkFrameFixture? = null
    /** 事件主题订阅的回环 fixture（独立状态机，见 TopicFrameFixture）。 */
    private var topicFixture: TopicFrameFixture? = null
    /** Provider 健康状态的回环 fixture（独立状态机，见 HealthFrameFixture）。 */
    private var healthFixture: HealthFrameFixture? = null
    /** 配置重载通知的回环 fixture（独立状态机，见 ReloadFrameFixture）。 */
    private var reloadFixture: ReloadFrameFixture? = null
    /** 托管模式的回环 fixture：由身份文件驱动的控制面，验收配置下发 / 状态上报 / 指标推送与零监听。 */
    private var managedFixture: ManagedConfigFixture? = null
    /** 场景的监听器观测点：fixture 与三个监听器共享同一实例（计数即证据）。 */
    private val reloadState = ReloadFixtureState()
    /** 场景的三个监听器注册句柄：onDisable 一并关闭，避免留下未注销的监听器。 */
    private val reloadHandles = mutableListOf<Registration>()
    private var storageSession: Any? = null
    /** 业务域注册句柄：onDisable 关闭它，验证陈旧句柄保护。 */
    private var businessHandle: Registration? = null
    /** 旧契约域的注册句柄：证明旧签名插件仍能按句柄注销。 */
    private var legacyBusinessHandle: Registration? = null
    /** 场景的三个域注册句柄：onDisable 一并关闭，避免留下未注销的 Provider。 */
    private val healthHandles = mutableListOf<Registration>()
    /** 场景里三个 Provider 的 `dispatch` 调用计数：查询路径必须始终为 0。 */
    private val healthDispatches = AtomicInteger()
    /** 场景里被真正派发过的域；非空即证明查询路径违规派发。 */
    private val healthDispatchedDomains = ConcurrentHashMap.newKeySet<String>()
    private val foliaPlayers = ConcurrentHashMap.newKeySet<String>()
    private val serverOpsPlayers = ConcurrentHashMap.newKeySet<String>()
    private val foliaPlayersSeparated = AtomicBoolean(false)
    private val foliaLoadEnabled = AtomicBoolean(false)
    private val foliaLoadRuns = AtomicInteger()
    private val foliaTargetRegionId = AtomicLong(UNKNOWN_REGION_ID)
    private val foliaControlRegionId = AtomicLong(UNKNOWN_REGION_ID)
    /** 任务实际所在的 chunk 坐标；与 region id 一起构成唯一身份（一个 region 可覆盖多个 chunk）。 */
    @Volatile private var foliaTargetChunkX = UNKNOWN_CHUNK_COORDINATE
    @Volatile private var foliaTargetChunkZ = UNKNOWN_CHUNK_COORDINATE
    @Volatile private var foliaControlChunkX = UNKNOWN_CHUNK_COORDINATE
    @Volatile private var foliaControlChunkZ = UNKNOWN_CHUNK_COORDINATE
    // Folia 调度任务匣：io.papermc 类型只允许出现在嵌套类中，主类被旧版本服务器反射时不得触发类缺失。
    private var foliaTaskBox: Any? = null
    private var foliaBaseline: ReadApiConsumer.FoliaRegionPair? = null
    @Volatile private var foliaLoadSink = 0L

    override fun onLoad() {
        when (scenario) {
            E2eScenario.BRIDGE_FIXTURE -> {
                bridgeFixture = ProtocolWorkerFixture.startFromProbeConfiguration(dataFolder.parentFile)
            }
            // 分片场景同样要在服务端启动前开始监听：探针的反向连接一建立就会连上来。
            E2eScenario.CHUNK_FIXTURE -> {
                chunkFixture = ChunkFrameFixture.startFromProbeConfiguration(dataFolder.parentFile, CHUNK_MAX_FRAME_BYTES)
            }
            // 主题订阅场景同理：连接一建立探针就会先发 hello。
            E2eScenario.TOPIC_FIXTURE -> {
                topicFixture = TopicFrameFixture.startFromProbeConfiguration(dataFolder.parentFile)
            }
            // 健康状态场景同理：探针一连上就发 hello，fixture 必须先在监听。
            E2eScenario.HEALTH_FIXTURE -> {
                healthFixture = HealthFrameFixture.startFromProbeConfiguration(dataFolder.parentFile)
            }
            // 配置重载场景同理：fixture 与监听器共享同一份计数观测点。
            E2eScenario.RELOAD_FIXTURE -> {
                reloadFixture = ReloadFrameFixture.startFromProbeConfiguration(dataFolder.parentFile, reloadState)
            }
            // 托管模式场景（含版本矩阵）：探针同样一连上就发 hello，fixture 必须提前监听（端口来自身份文件）。
            E2eScenario.MANAGED_CONFIG,
            E2eScenario.MANAGED_CONFIG_PAPER188,
            E2eScenario.MANAGED_CONFIG_PAPER1211,
            -> {
                managedFixture = ManagedConfigFixture.startFromIdentityFile(dataFolder.parentFile)
            }
            // 拒绝凭据场景：夹具先回 401 再 403，之后才升级——验“被拒也不降级”与“控制面恢复后能连上”。
            E2eScenario.MANAGED_AUTH_REJECT -> {
                managedFixture = ManagedConfigFixture.startWithAuthReject(dataFolder.parentFile)
            }
            E2eScenario.READ_API,
            E2eScenario.STORAGE_SPI,
            E2eScenario.NETWORK_FORENSICS_BUNGEE,
            E2eScenario.MATRIX_SMOKE,
            -> writeFastCollectionConfiguration()
            // 双区模板已包含快速采集配置，不得覆盖准备任务注入的回环端口和临时凭据。
            E2eScenario.FOLIA_OBSERVED_REGIONS, E2eScenario.TERRAIN_PREPARATION -> Unit
            // 本场景的 config.yml 由 prepareIncisionStartupConfiguration 在服启动前写入模板，
            // 这里再写就太晚了：TabooLib 在 LOAD 阶段已读完并缓存了配置。
            E2eScenario.INCISION_STARTUP -> Unit
            E2eScenario.MCP_DIAGNOSTICS_PAPER -> Unit
            // serverops 真机写动作场景的 config.yml 由 prepare 任务在服启动前写入，LOAD 阶段不能再改。
            E2eScenario.SERVEROPS_REALTIME -> Unit
            // 专属夹具自行管理配置、断言和结果文件。
            E2eScenario.DEDICATED_HARNESS -> Unit
        }
    }

    override fun onEnable() {
        if (scenario == E2eScenario.DEDICATED_HARNESS) return
        resultWriter = ScenarioResultWriter(resolveResultFile())
        if (scenario == E2eScenario.TERRAIN_PREPARATION) {
            val expectFolia = System.getenv(SCENARIO_ENV) == "terrain-folia"
            if (expectFolia != isFoliaServer) return fail("地图准备平台不匹配")
            val preparation = TerrainPreparation(
                this, isFoliaServer, ::runLater, checkNotNull(resultWriter), { text, details -> pass(text, details) }, ::fail,
            )
            runLater(160L, preparation::start)
            return
        }
        registerStartupListenerIfNeeded()
        server.pluginManager.registerEvents(this, this)
        if (scenario == E2eScenario.READ_API || scenario == E2eScenario.MATRIX_SMOKE) {
            // 矩阵覆盖慢启动旧版本(1.16.5 首启画像可达 40s+)，冒烟窗口按场景放宽。
            val attempts = if (scenario == E2eScenario.MATRIX_SMOKE) MATRIX_READ_API_ATTEMPTS else READ_API_ATTEMPTS
            runLater { checkReadApi(attempts) }
        }
        if (scenario == E2eScenario.INCISION_STARTUP) {
            // 织入在 CONST 阶段完成，但首个启动画像要等 ServerLoadEvent + 延迟装配；给足轮询窗口。
            runLater { checkIncisionInjected(READ_API_ATTEMPTS) }
        }
        if (scenario == E2eScenario.FOLIA_OBSERVED_REGIONS) {
            runLater { awaitFoliaPlayers(FOLIA_PLAYER_ATTEMPTS) }
        }
        if (scenario == E2eScenario.MCP_DIAGNOSTICS_PAPER) {
            // 判定全在 verifyMcp 的契约断言里：通过与否由 ScenarioResultWriter 汇总，失败会点名具体断言，
            // 不再用"零断言守卫放行"掩盖"断言到底跑了没有"。
            Thread({ runCatching { verifyMcp() }
                .onSuccess { pass("MCP Paper 端到端验收通过", it) }
                .onFailure { fail("MCP 验收失败:${it.message}") } }, "serverprobe-e2e-mcp").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** ServerLoadEvent 桥回调：参数降级为布尔，保持主类签名不引用 1.12 才存在的事件类型。 */
    fun handleServerLoad(startup: Boolean) {
        if (!startup) {
            return
        }
        when (scenario) {
            E2eScenario.STORAGE_SPI -> installStorageScenario()
            E2eScenario.BRIDGE_FIXTURE -> startBridgeScenario()
            E2eScenario.CHUNK_FIXTURE -> startChunkScenario()
            E2eScenario.TOPIC_FIXTURE -> startTopicScenario()
            E2eScenario.HEALTH_FIXTURE -> startHealthScenario()
            E2eScenario.RELOAD_FIXTURE -> startReloadScenario()
            E2eScenario.MANAGED_CONFIG -> startManagedScenario()
            E2eScenario.MANAGED_CONFIG_PAPER188 -> startManagedScenario()
            E2eScenario.MANAGED_CONFIG_PAPER1211 -> startManagedScenario()
            E2eScenario.MANAGED_AUTH_REJECT -> startManagedScenario()
            E2eScenario.SERVEROPS_REALTIME -> startServerOpsRealtimeScenario()
            E2eScenario.TERRAIN_PREPARATION -> Unit
            E2eScenario.READ_API,
            E2eScenario.INCISION_STARTUP,
            E2eScenario.NETWORK_FORENSICS_BUNGEE,
            E2eScenario.MCP_DIAGNOSTICS_PAPER,
            E2eScenario.MATRIX_SMOKE,
            E2eScenario.DEDICATED_HARNESS,
            -> Unit
            E2eScenario.FOLIA_OBSERVED_REGIONS -> prewarmEntityTypesForFolia()
        }
    }

    /**
     * 预热 CraftBukkit 的实体类型注册表。
     *
     * <h3>为什么必须预热</h3>
     * 首个玩家登录时 `PlayerList.canPlayerLogin` → `ServerPlayer.getBukkitEntity` →
     * `CraftEntityTypes.<clinit>`。该静态初始化要注册全部实体类型，首次在本机实测耗时
     * **5 个以上秒**；而它跑在 **global region 线程**上，会触发 Folia 的 watchdog
     * （`Global region has not responded in ...`），进而连带 level 初始化在 region 线程上抢跑、
     * 报 `Cannot asynchronously load chunks` —— 整个服务端启动失败。
     *
     * 预热把它移到“服务端已就绪、bot 尚未登录”的窗口：此时同样在主线程做一次初始化，
     * watchdog 的判定对象是**单个 tick** 的响应性，启动末尾的一次性预热不会让 tick 卡住。
     *
     * 保留 `Class.forName` 是刻意的：`CraftEntityTypes` 是 CraftBukkit 内部类，
     * 编译期不应依赖 NMS 符号（本模块只面向 Bukkit API），且此处的目的不是调用成员，
     * 而是**触发类的静态初始化**——`Class.forName` 带 `initialize=true` 是唯一不依赖
     * 版本化包名的触发方式（成员反射反而更脆）；类不存在或初始化失败都不影响验收。
     */
    private fun prewarmEntityTypesForFolia() {
        val startedAt = System.currentTimeMillis()
        // **同步**执行：必须赶在 bot 登录之前完成，否则预热毫无意义。
        // 此时服务端刚就绪、还没有玩家，这次阻塞发生在一个“尚无 tick 压力”的窗口。
        runCatching {
            Class.forName("org.bukkit.craftbukkit.entity.CraftEntityTypes", true, javaClass.classLoader)
        }.onSuccess {
            logger.info("Folia 实体类型表预热完成，耗时 ${System.currentTimeMillis() - startedAt}ms（首个玩家登录不再触发慢初始化）")
        }.onFailure {
            // 预热失败不影响验收：真实登录路径仍会自己初始化，只是可能慢。
            logger.warning("Folia 实体类型表预热失败（不影响验收）：${it.message}")
        }
    }

    /** 仅在依赖 ServerLoadEvent 的场景注册桥监听；事件类缺失（1.11-）时静默跳过，保证旧版本可加载。 */
    private fun registerStartupListenerIfNeeded() {
        val needsStartupEvent = scenario == E2eScenario.STORAGE_SPI ||
            scenario == E2eScenario.BRIDGE_FIXTURE ||
            scenario == E2eScenario.CHUNK_FIXTURE ||
            scenario == E2eScenario.TOPIC_FIXTURE ||
            scenario == E2eScenario.HEALTH_FIXTURE ||
            // Folia 场景需要该事件在“服务端刚就绪”这一刻预热实体类型表，
            // 否则首个 bot 登录会在 global region 线程上慢过 watchdog 阈值。
            scenario == E2eScenario.FOLIA_OBSERVED_REGIONS ||
            scenario == E2eScenario.RELOAD_FIXTURE ||
            // 托管模式同样在启动完成后才开验收：探针需先完成模式判定与首份指标快照。
            scenario == E2eScenario.MANAGED_CONFIG ||
            scenario == E2eScenario.MANAGED_CONFIG_PAPER188 ||
            scenario == E2eScenario.MANAGED_CONFIG_PAPER1211 ||
            scenario == E2eScenario.MANAGED_AUTH_REJECT ||
            // serverops 真机场景同样等 ServerLoadEvent：探针注册完业务域后才允许派发动作。
            scenario == E2eScenario.SERVEROPS_REALTIME
        if (!needsStartupEvent) return
        if (runCatching { Class.forName("org.bukkit.event.server.ServerLoadEvent", false, javaClass.classLoader) }.isFailure) {
            // 旧版服务端（1.8~1.12）没有 ServerLoadEvent：按固定延时进场景，否则永远等不到“启动完成”信号。
            runLater(FALLBACK_START_TICKS) { handleServerLoad(true) }
            return
        }
        server.pluginManager.registerEvents(ServerLoadBridge(this), this)
    }

    /** 玩家加入事件只记录身份；世界读取与传送均转到 Folia 全局区域调度器。 */
    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        if (scenario == E2eScenario.FOLIA_OBSERVED_REGIONS) {
            foliaPlayers += event.player.name
        }
        if (scenario == E2eScenario.SERVEROPS_REALTIME) {
            serverOpsPlayers += event.player.name
        }
    }

    override fun onDisable() {
        // 先解注册再停 fixture：让探针在桥仍可用时收到域下线，避免日志里出现"桥已关仍推 manifest"的噪声。
        unregisterBusinessProvider()
        stopFoliaRegionTasks()
        bridgeFixture?.close()
        managedFixture?.close()
        chunkFixture?.close()
        topicFixture?.close()
        healthFixture?.close()
        reloadFixture?.close()
    }

    /**
     * 轮询公开画像，直到 Incision 织入生效并产出逐插件耗时。
     *
     * <p>这条场景是“切点真的被织入”的唯一真机判据：单元测试只能证明切点字符串编进了常量池，
     * 证明不了 Incision 真的把 `SimplePluginManager#enablePlugin` 织上了。
     * `incisionActive=true` 由 `afterEnablePlugin` 实际执行过才会置位，因此它不可伪造。</p>
     */
    private fun checkIncisionInjected(remaining: Int) {
        val evidence = runCatching { ReadApiConsumer.readIncisionEvidence() }.getOrNull()
        if (evidence != null) {
            pass("Incision 已织入 SimplePluginManager#enablePlugin 并产出逐插件实测耗时", evidence, requireAssertions = false)
            return
        }
        if (remaining == 0) {
            fail("Incision 未在限定时间内织入生效（incisionActive 未变 true 或未产出逐插件耗时）")
            return
        }
        runLater { checkIncisionInjected(remaining - 1) }
    }

    /** 轮询只读门面，直到真实采样快照与启动画像都已准备完成。 */
    private fun checkReadApi(remaining: Int) {
        // 早期快照可能尚未携带 Tick 指标(readEvidence 内的严格校验会抛异常):
        // 按"未就绪"容错重试,异常终止轮询会错失后续就绪窗口。
        val evidence = runCatching { ReadApiConsumer.readEvidence() }.getOrNull()
        if (evidence == null) {
            retryReadApi(remaining)
            return
        }
        if (scenario != E2eScenario.READ_API) {
            pass("第三方插件已经公开门面读到运行快照与启动画像", evidence, requireAssertions = false)
            return
        }
        // FR-26:historySnapshots 明示"可能读盘、宜异步",主线程调用是该 API 的红线,故另起线程调用。
        Thread({
            val history = runCatching { ReadApiConsumer.readHistoryEvidence(historyMetricsRoot(), HISTORY_READ_LIMIT) }.getOrNull()
            if (history == null) {
                retryReadApi(remaining)
                return@Thread
            }
            pass("第三方插件已经公开门面读到运行快照、启动画像与落盘历史指标", evidence + history, requireAssertions = false)
        }, HISTORY_THREAD_NAME).apply { isDaemon = true; start() }
    }

    /** 读 API 未就绪时的轮询收尾：用尽次数则判失败，否则退回主线程继续下一轮。 */
    private fun retryReadApi(remaining: Int) {
        if (remaining == 0) {
            fail("读取 API 未在限定时间内提供快照、启动画像与落盘历史指标")
            return
        }
        runLater { checkReadApi(remaining - 1) }
    }

    /** 探针指标历史根目录：harness 数据目录与插件数据目录同级（plugins/）。 */
    private fun historyMetricsRoot(): File = File(dataFolder.parentFile, "ServerProbe/data/metrics")

    /** 等待两个真实协议 bot 入服，分散到不同 region 后验收公开快照。 */
    private fun awaitFoliaPlayers(remaining: Int) {
        val players = server.onlinePlayers.map { it.name }.filter(foliaPlayers::contains).sorted()
        if (players.size < REQUIRED_FOLIA_PLAYERS) {
            retryFoliaPlayers(remaining)
            return
        }
        if (foliaPlayersSeparated.compareAndSet(false, true)) {
            prepareFoliaRegions(players.take(REQUIRED_FOLIA_PLAYERS))
        }
    }

    /** 分别在主世界与下界建立已加载 region，避免同世界空区域被 Folia 合并。 */
    private fun prepareFoliaRegions(players: List<String>) {
        forceLoad(OVERWORLD_DIMENSION, FOLIA_TARGET_BLOCK, FOLIA_TARGET_BLOCK)
        forceLoad(NETHER_DIMENSION, FOLIA_TARGET_BLOCK, FOLIA_TARGET_BLOCK)
        runLater(FOLIA_CHUNK_LOAD_TICKS) {
            placeAndTeleport(players[0], OVERWORLD_DIMENSION, FOLIA_TARGET_BLOCK, FOLIA_TARGET_BLOCK)
            placeAndTeleport(players[1], NETHER_DIMENSION, FOLIA_TARGET_BLOCK, FOLIA_TARGET_BLOCK)
            startFoliaRegionTasks()
            runLater(FOLIA_SETTLE_TICKS) { checkObservedRegions(FOLIA_OBSERVE_ATTEMPTS) }
        }
    }

    /** 远端区块未加载时不得直接传送，否则 bot 会在尚未生成的区域坠落。 */
    private fun forceLoad(dimension: String, x: Int, z: Int) {
        check(inDimension(dimension, "forceload add $x $z")) {
            "无法强制加载 Folia 验收区块:$dimension:$x,$z"
        }
    }

    /**
     * 在目标位置铺设落脚点，避免协议 bot 从高空坠落后污染 region 稳定样本。
     *
     * 必须**先清空玩家身体占据的两格**再垫脚：只 setblock 落脚点是不够的——
     * 该坐标上方可能正好有世界生成的方块（悬空平台、洞穴顶），玩家 `tp` 进去会被卡在方块里，
     * 几十秒后 `suffocated in a wall` 死亡。玩家一死，该 region 的 `playerCount` 归零，
     * `ObservedRegionTracker.onTickStart` 会走 `pause()` 分支，这个 region 从此不再产生样本，
     * 配对与隔离断言随之失败——“负载没抬起来”的真实原因其实是 bot 已经不在了。
     */
    private fun placeAndTeleport(name: String, dimension: String, x: Int, z: Int) {
        check(inDimension(dimension, "setblock $x ${FOLIA_TELEPORT_Y} $z minecraft:air")) {
            "无法清空 Folia 验收点位（脚）:$name"
        }
        check(inDimension(dimension, "setblock $x ${FOLIA_TELEPORT_Y + 1} $z minecraft:air")) {
            "无法清空 Folia 验收点位（头）:$name"
        }
        check(inDimension(dimension, "setblock $x ${FOLIA_TELEPORT_Y - 1} $z minecraft:stone")) {
            "无法放置 Folia 验收落脚点:$name"
        }
        teleport(name, dimension, x, z)
        // 兜底：即使世界生成出了意外，也让 bot 不至于因窒息/坠落而消失（存活才有样本）。
        inDimension(dimension, "effect give $name minecraft:resistance 9999 4 true")
        inDimension(dimension, "effect give $name minecraft:fire_resistance 9999 4 true")
    }

    private fun teleport(name: String, dimension: String, x: Int, z: Int) {
        check(inDimension(dimension, "tp $name $x $FOLIA_TELEPORT_Y $z")) {
            "无法传送 Folia 验收 bot:$name"
        }
    }

    /** 控制台命令仅在全局区域调度器调用；维度切换不读取任何 region 所有权数据。 */
    private fun inDimension(dimension: String, command: String): Boolean =
        Bukkit.dispatchCommand(server.consoleSender, "minecraft:execute in $dimension run $command")

    /** 在两个已含玩家的 region 运行轻量身份采样；仅目标 region 在后续启用 CPU 负载。 */
    private fun startFoliaRegionTasks() {
        foliaTaskBox = FoliaTaskBox()
        runCatching {
            val overworld = worldFor(org.bukkit.World.Environment.NORMAL)
            val nether = worldFor(org.bukkit.World.Environment.NETHER)
            scheduleFoliaRegionTask(overworld, FOLIA_TARGET_BLOCK, FOLIA_TARGET_BLOCK, foliaTargetRegionId, true)
            scheduleFoliaRegionTask(
                nether,
                FOLIA_TARGET_BLOCK,
                FOLIA_TARGET_BLOCK,
                foliaControlRegionId,
                false,
            )
        }.onFailure { error ->
            stopFoliaRegionTasks()
            fail("启动 Folia region 受控负载失败:${error.message}")
        }
    }

    /** 通过环境类型选择真实世界，避免把服务器可配置的 Bukkit 世界名写死。 */
    private fun worldFor(environment: org.bukkit.World.Environment): org.bukkit.World =
        requireNotNull(server.worlds.firstOrNull { it.environment == environment }) { "未找到 Folia 验收世界:$environment" }

    /** 官方 RegionScheduler 保证任务在指定 chunk 当前所属的真实 region tick 内执行。 */
    private fun scheduleFoliaRegionTask(
        world: org.bukkit.World,
        x: Int,
        z: Int,
        regionId: AtomicLong,
        isTarget: Boolean,
    ) {
        val chunkX = x shr CHUNK_COORDINATE_BITS
        val chunkZ = z shr CHUNK_COORDINATE_BITS
        val task = server.regionScheduler.runAtFixedRate(
            this,
            world,
            chunkX,
            chunkZ,
            Consumer {
                regionId.set(E2eFoliaRegionIdAccess.currentRegionId())
                // 必须同时记住**实际坐标**：一个 Folia region 可覆盖多个 chunk，生产侧因此用
                // (internalId, worldName, centerChunkX, centerChunkZ) 四元组做身份（见
                // ObservedRegionTracker.RegionKey）。只用 id 匹配会撞到同一 region 里别的 chunk 条目，
                // 拿到的是没被我们加载的那个 chunk 的样本——p95 抬升就被摊薄了。
                if (isTarget) {
                    foliaTargetChunkX = chunkX
                    foliaTargetChunkZ = chunkZ
                } else {
                    foliaControlChunkX = chunkX
                    foliaControlChunkZ = chunkZ
                }
                if (isTarget && foliaLoadEnabled.get()) {
                    consumeFoliaRegionCpu()
                    foliaLoadRuns.incrementAndGet()
                }
            },
            FIRST_REGION_TASK_DELAY_TICKS,
            REGION_TASK_PERIOD_TICKS,
        )
        val box = foliaTaskBox as? FoliaTaskBox ?: return
        if (isTarget) box.target = task else box.control = task
    }

    /** 固定时长的纯 CPU 自旋只发生在目标 region tick 线程，绝不等待、IO 或触及全局线程。 */
    private fun consumeFoliaRegionCpu() {
        val deadline = System.nanoTime() + FOLIA_LOAD_BUDGET_NANOS
        var value = foliaLoadSink
        while (System.nanoTime() < deadline) {
            value = value * LOAD_MULTIPLIER + LOAD_INCREMENT
            Thread.onSpinWait()
        }
        foliaLoadSink = value
    }

    /** 停止两个 region 调度任务，确保踢人和关闭后不再保留受控负载。 */
    private fun stopFoliaRegionTasks() {
        (foliaTaskBox as? FoliaTaskBox)?.stop(foliaLoadEnabled)
    }

    /** 按任务实际所在的 region 身份（id + 坐标）取配对快照，避免拿到同一 region 里其他 chunk 的样本。 */
    private fun currentFoliaPair(): ReadApiConsumer.FoliaRegionPair? = ReadApiConsumer.observedRegionPair(
        foliaTargetRegionId.get(),
        foliaControlRegionId.get(),
        foliaTargetChunkX,
        foliaTargetChunkZ,
        foliaControlChunkX,
        foliaControlChunkZ,
    )

    /** 验收 Region 明细、真实样本与每世界加权汇总均通过公共读取接口可见。 */
    private fun checkObservedRegions(remaining: Int) {
        val globalTick = ReadApiConsumer.foliaGlobalTickPresent()
        if (globalTick != true) {
            if (globalTick == false) {
                fail("Folia 全局 TPS/MSPT 未呈现 global region 的 tick 健康度")
            } else if (remaining == 0) {
                fail("Folia 全局 tick source 未在限定时间内就绪")
            } else {
                runLater { checkObservedRegions(remaining - 1) }
            }
            return
        }
        val targetId = foliaTargetRegionId.get()
        val controlId = foliaControlRegionId.get()
        val evidence = ReadApiConsumer.readObservedRegionEvidence()
        val pair = currentFoliaPair()
        if (evidence != null && pair != null) {
            smokeFoliaTpsCommand()
            // 先静置，再采基线：此刻 bot 刚登录、刚传送、区块刚生成，region p95 正在高位。
            // 若现在就把这个高位当成「无负载基线」，加压后服务器反而平稳下来，targetΔ 会为负。
            runLater(FOLIA_BASELINE_SETTLE_TICKS) { captureFoliaBaseline(FOLIA_LOAD_OBSERVE_ATTEMPTS) }
            return
        }
        if (remaining == 0) {
            fail("Folia 已观测 region 未在限定时间内形成两个真实区域样本:${ReadApiConsumer.observedRegionDiagnostic(targetId, controlId)}")
            return
        }
        runLater { checkObservedRegions(remaining - 1) }
    }

    /** 静置之后才采基线；TickReport 仍可能包含启动/区块生成历史，目标值仅作诊断参照。 */
    private fun captureFoliaBaseline(remaining: Int) {
        val pair = currentFoliaPair()
        if (pair != null) {
            logger.info(
                "Folia 隔离基线已采集：targetP95=${pair.target.msptP95} controlP95=${pair.control.msptP95}；" +
                    "target 的 1 分钟 TickReport 可能包含启动/区块生成历史，targetDelta 仅作诊断，不作为负载通过条件",
            )
            foliaBaseline = pair
            foliaLoadEnabled.set(true)
            // 加压后必须跑满一个完整采样窗口，否则 p95 里仍混着基线样本，抬升会被稀释。
            runLater(FOLIA_LOAD_SETTLE_TICKS) { checkFoliaRegionIsolation(FOLIA_LOAD_OBSERVE_ATTEMPTS) }
            return
        }
        if (remaining == 0) {
            fail("Folia 静置后未能重取基线样本")
            return
        }
        runLater { captureFoliaBaseline(remaining - 1) }
    }

    /** 只在目标 region 的真实 tick 上运行有界 CPU 负载，以验证分区指标隔离。 */
    private fun checkFoliaRegionIsolation(remaining: Int) {
        val baseline = foliaBaseline ?: error("Folia 负载基线尚未形成")
        val globalTick = ReadApiConsumer.foliaGlobalTickPresent()
        if (globalTick == false) {
            fail("Folia 全局 TPS/MSPT 未呈现 global region 的 tick 健康度")
            return
        }
        if (globalTick == null) {
            if (remaining == 0) {
                fail("Folia 全局 tick source 在受控负载期间丢失")
            } else {
                runLater { checkFoliaRegionIsolation(remaining - 1) }
            }
            return
        }
        val evidence = ReadApiConsumer.readObservedRegionEvidence()
        val pair = currentFoliaPair()
        val isolation = pair?.let { regionIsolationEvidence(baseline, it) }
        val loadRuns = foliaLoadRuns.get()
        if (evidence != null && pair != null && isolation != null && loadRuns >= MIN_FOLIA_LOAD_RUNS) {
            recordFoliaAssertions(globalTick, evidence, pair, isolation, loadRuns)
            verifyFoliaExports(pair, evidence + isolation)
            return
        }
        if (remaining == 0) {
            fail("Folia 受控 region 负载未形成隔离的 MSPT 证据（${foliaIsolationDiagnostic(baseline)}）")
            return
        }
        runLater { checkFoliaRegionIsolation(remaining - 1) }
    }

    /** 两个玩家仍在线时异步抓取导出数据，完成后才回到全局区域踢人、验证过期。 */
    private fun verifyFoliaExports(pair: ReadApiConsumer.FoliaRegionPair, evidence: Map<String, String>) {
        val configFile = File(dataFolder.parentFile, "$SERVER_PROBE_PLUGIN/config.yml")
        kotlin.concurrent.thread(isDaemon = true, name = "serverprobe-e2e-folia-exports") {
            runCatching {
                val timestamp = FoliaRegionExports.verify(configFile, pair, checkNotNull(resultWriter))
                val details = evidence + ("exportsSnapshotMs" to timestamp.toString())
                runSync {
                    kickFoliaPlayers()
                    runLater(FOLIA_EXPIRE_SETTLE_TICKS) {
                        checkObservedRegionsExpired(details, FOLIA_EXPIRE_ATTEMPTS)
                    }
                }
            }.onFailure { fail("Folia 双区导出验收失败：$it") }
        }
    }

    /** 仅在所有实时证据最终成立时登记 Folia 场景断言，等待期间不写入失败断言。 */
    private fun recordFoliaAssertions(
        globalTick: Boolean,
        evidence: Map<String, String>,
        pair: ReadApiConsumer.FoliaRegionPair,
        isolation: Map<String, String>,
        loadRuns: Int,
    ) {
        val target = pair.target
        val control = pair.control
        val regionCount = evidence["regions"]?.toIntOrNull() ?: 0
        val worldCount = evidence["worlds"]?.toIntOrNull() ?: 0
        val aggregateSamples = evidence["samples"]?.toLongOrNull() ?: 0L
        val lateralGap = (target.msptP95 ?: 0.0) - (control.msptP95 ?: 0.0)
        val lateralGapDelta = isolation["lateralGapDelta"]?.toDoubleOrNull() ?: Double.NaN
        val globalPercentilesOrdered = ReadApiConsumer.foliaGlobalMsptPercentilesOrdered()
        val regionPercentilesOrdered = listOf(target, control).all { region ->
            val p95 = region.msptP95
            val p99 = region.msptP99
            p95 != null && p99 != null && p95 <= p99
        }
        val regionTpsPercentilesOrdered = listOf(target, control).all { region ->
            val p95 = region.tpsP95
            val p99 = region.tpsP99
            p95 != null && p99 != null && p95 >= p99
        }
        val twoObservedRegions = target.worldName != control.worldName &&
            target.isObserved && control.isObserved &&
            target.playerCount > 0 && control.playerCount > 0 &&
            target.sampleCount > 0 && control.sampleCount > 0
        val aggregatePresent = regionCount >= REQUIRED_FOLIA_PLAYERS && worldCount >= REQUIRED_FOLIA_PLAYERS && aggregateSamples > 0
        val isolationPassed = lateralGapDelta >= MIN_TARGET_MSPT_DELTA
        resultWriter?.assertTrue(
            "folia.global-tick-source",
            globalTick,
            "source=FOLIA_GLOBAL_REGION",
        )
        resultWriter?.assertTrue(
            "folia.mspt-percentile-order",
            globalPercentilesOrdered == true && regionPercentilesOrdered,
            "globalOrdered=$globalPercentilesOrdered regionOrdered=$regionPercentilesOrdered " +
                "targetP95/P99=${target.msptP95}/${target.msptP99} controlP95/P99=${control.msptP95}/${control.msptP99}",
        )
        resultWriter?.assertTrue(
            "folia.tps-percentile-order",
            regionTpsPercentilesOrdered,
            "regionOrdered=$regionTpsPercentilesOrdered " +
                "targetP95/P99=${target.tpsP95}/${target.tpsP99} controlP95/P99=${control.tpsP95}/${control.tpsP99}",
        )
        resultWriter?.assertTrue(
            "folia.observed-region-pair",
            twoObservedRegions,
            "target=${target.worldName}:${target.foliaRegionId} control=${control.worldName}:${control.foliaRegionId}",
        )
        resultWriter?.assertTrue(
            "folia.observed-region-aggregates",
            aggregatePresent,
            "regions=$regionCount worlds=$worldCount samples=$aggregateSamples",
        )
        resultWriter?.assertTrue(
            "folia.controlled-load-runs",
            loadRuns >= MIN_FOLIA_LOAD_RUNS,
            "loadRuns=$loadRuns(需≥$MIN_FOLIA_LOAD_RUNS)",
        )
        resultWriter?.assertTrue(
            "folia.region-isolation-gap",
            isolationPassed,
            "lateralGap=$lateralGap lateralGapDelta=$lateralGapDelta(需≥$MIN_TARGET_MSPT_DELTA)",
        )
    }

    /**
     * 失败时的最小诊断：把“到底是负载没跑起来、还是被对照 region 的噪声压过去”一次说清。
     *
     * 没有这行信息时，失败只能看到一句笼统的结论，无法区分下面三种情形：
     * ① 负载没跑（`loadRuns` 不足）；② 目标抬升不够（噪声/负载偏小）；③ 对照 region 也在被抬升（非隔离）。
     */
    private fun foliaIsolationDiagnostic(baseline: ReadApiConsumer.FoliaRegionPair): String {
        val runs = foliaLoadRuns.get()
        val pair = runCatching { currentFoliaPair() }.getOrNull()
        val deltas = if (pair == null) {
            "配对不可用(target=${foliaTargetRegionId.get()},control=${foliaControlRegionId.get()})"
        } else {
            val targetP95 = pair.target.msptP95 ?: 0.0
            val controlP95 = pair.control.msptP95 ?: 0.0
            val lateralGap = targetP95 - controlP95
            val baselineTargetP95 = baseline.target.msptP95 ?: 0.0
            val baselineControlP95 = baseline.control.msptP95 ?: 0.0
            val baselineLateralGap = baselineTargetP95 - baselineControlP95
            val lateralGapDelta = lateralGap - baselineLateralGap
            val controlDelta = controlP95 - baselineControlP95
            "targetP95=$targetP95 controlP95=$controlP95 lateralGap=$lateralGap " +
                "baselineLateralGap=$baselineLateralGap lateralGapDelta=$lateralGapDelta(需≥$MIN_TARGET_MSPT_DELTA) " +
                "baselineTarget=$baselineTargetP95 baselineControl=$baselineControlP95 " +
                "controlDelta=$controlDelta(需≤$MAX_CONTROL_MSPT_DRIFT)"
        }
        return "loadRuns=$runs(需≥$MIN_FOLIA_LOAD_RUNS), $deltas"
    }

    /** 控制台命令仅作真实运行烟测，详细数值仍以公开 API 的强断言为准。 */
    private fun smokeFoliaTpsCommand() {
        check(Bukkit.dispatchCommand(server.consoleSender, "probe tps")) { "Folia /probe tps 命令执行失败" }
    }

    /**
     * 判定分区隔离是否成立。
     *
     * Folia 的 1 分钟 TickReport 可能携带启动/区块生成历史，目标 region 的绝对 p95 即使很高，
     * 也不能单独证明测试负载生效。因此基线与加压阶段都覆盖完整窗口，判据要求同一对 region
     * 的 target-control 差额至少扩大 MIN_TARGET_MSPT_DELTA；同时保留对照漂移和最少负载次数门槛。
     */
    private fun regionIsolationEvidence(
        baseline: ReadApiConsumer.FoliaRegionPair,
        current: ReadApiConsumer.FoliaRegionPair,
    ): Map<String, String>? {
        val baselineTargetP95 = baseline.target.msptP95 ?: return null
        val baselineControlP95 = baseline.control.msptP95 ?: return null
        val targetP95 = current.target.msptP95 ?: return null
        val controlP95 = current.control.msptP95 ?: return null
        val targetDelta = targetP95 - baselineTargetP95
        val controlDelta = controlP95 - baselineControlP95
        val lateralGap = targetP95 - controlP95
        val baselineLateralGap = baselineTargetP95 - baselineControlP95
        val lateralGapDelta = lateralGap - baselineLateralGap
        // 受控负载必须让 target-control 差额相对同一对 region 的基线扩大，而非只看当前横向差。
        if (!foliaIsolationEvidencePasses(
                baselineTargetP95,
                baselineControlP95,
                targetP95,
                controlP95,
                MIN_TARGET_MSPT_DELTA,
                MAX_CONTROL_MSPT_DRIFT,
            )
        ) {
            return null
        }
        // 对照 region 未被加压，若它相对基线明显抬升，横向差可能来自外部噪声，不能算隔离证据。
        if (controlDelta > MAX_CONTROL_MSPT_DRIFT) {
            return null
        }
        return mapOf(
            "targetRegionId" to current.target.foliaRegionId.toString(),
            "controlRegionId" to current.control.foliaRegionId.toString(),
            "targetP95" to targetP95.toString(),
            "controlP95" to controlP95.toString(),
            "lateralGap" to lateralGap.toString(),
            "baselineLateralGap" to baselineLateralGap.toString(),
            "lateralGapDelta" to lateralGapDelta.toString(),
            "targetP95Delta" to targetDelta.toString(),
            "controlP95Delta" to controlDelta.toString(),
            "loadRuns" to foliaLoadRuns.get().toString(),
        )
    }

    /** 踢出两个协议 bot，验证配置的已观测 region 保留窗口实际生效。 */
    private fun kickFoliaPlayers() {
        stopFoliaRegionTasks()
        foliaPlayers.forEach { name -> Bukkit.dispatchCommand(server.consoleSender, "minecraft:kick $name 验收结束") }
    }

    private fun checkObservedRegionsExpired(evidence: Map<String, String>, remaining: Int) {
        val expired = ReadApiConsumer.observedRegionsExpired()
        if (expired) {
            resultWriter?.assertTrue("folia.observed-regions-expired", expired, "observedRegions=0 observedRegionWorlds=0")
            pass("Folia 真实 region tick 已形成明细、汇总并在离开后过期", evidence + ("expired" to "true"), requireAssertions = true)
            return
        }
        if (remaining == 0) {
            fail("Folia 玩家离开后已观测 region 未按配置过期")
            return
        }
        runLater { checkObservedRegionsExpired(evidence, remaining - 1) }
    }

    private fun retryFoliaPlayers(remaining: Int) {
        if (remaining == 0) {
            fail("Folia 验收未等到两个真实协议 bot 入服")
            return
        }
        runLater { awaitFoliaPlayers(remaining - 1) }
    }

    /** 在启动画像异步落盘前安装记录型存储，使两类真实写入都经过 SPI。 */
    private fun installStorageScenario() {
        runCatching {
            storageSession = ReadApiConsumer.installStorage()
            checkStorageWrites(STORAGE_ATTEMPTS)
        }.onFailure {
            fail("安装第三方存储失败:${it.message}")
        }
    }

    /** 等待启动画像与定时指标各至少一次真实写入后卸载替换。 */
    private fun checkStorageWrites(remaining: Int) {
        val session = requireStorageSession()
        val startupWrites = ReadApiConsumer.startupWrites(session)
        val historyWrites = ReadApiConsumer.historyWrites(session)
        if ((startupWrites == 0 || historyWrites == 0) && remaining > 0) {
            runLater { checkStorageWrites(remaining - 1) }
            return
        }
        resultWriter?.assertTrue("storage.startup-written", startupWrites > 0, "startupWrites=$startupWrites")
        resultWriter?.assertTrue("storage.history-written", historyWrites > 0, "historyWrites=$historyWrites")
        ReadApiConsumer.closeStorage(session)
        val closedAtMs = System.currentTimeMillis()
        val countAtClose = ReadApiConsumer.historyWrites(session)
        if (startupWrites == 0 || historyWrites == 0) {
            fail("第三方存储未收到两类写入：启动画像=$startupWrites，指标历史=$historyWrites")
            return
        }
        runLater { verifyStorageRestored(countAtClose, closedAtMs, STORAGE_ATTEMPTS) }
    }

    /** 异步等到默认文件出现新快照，再核对第三方计数，避免采集停摆被误判为回退成功。 */
    private fun verifyStorageRestored(historyWritesAtClose: Int, closedAtMs: Long, remaining: Int) {
        val session = requireStorageSession()
        Thread({
            val restored = runCatching {
                ReadApiConsumer.restoredStorageTimestamps(historyMetricsRoot(), closedAtMs, HISTORY_READ_LIMIT)
            }.getOrElse {
                fail("核对默认存储历史失败:${it.message}")
                return@Thread
            }
            val historyWrites = ReadApiConsumer.historyWrites(session)
            val unchanged = historyWrites == historyWritesAtClose
            if (unchanged && restored.isEmpty() && remaining > 0) {
                runLater { verifyStorageRestored(historyWritesAtClose, closedAtMs, remaining - 1) }
                return@Thread
            }
            val newest = restored.maxOrNull() ?: 0L
            resultWriter?.assertTrue("storage.third-party-stopped", unchanged, "关闭时=$historyWritesAtClose，当前=$historyWrites")
            resultWriter?.assertTrue("storage.default-restored", newest > closedAtMs, "关闭时刻=$closedAtMs，最新落盘=$newest")
            pass(
                "第三方存储写入及关闭注册后默认文件恢复校验",
                mapOf(
                    "startupWrites" to ReadApiConsumer.startupWrites(session).toString(),
                    "historyWrites" to historyWritesAtClose.toString(),
                    "historyWritesAfterClose" to historyWrites.toString(),
                    "storageClosedAtMs" to closedAtMs.toString(),
                    "restoredHistoryMatched" to restored.size.toString(),
                    "restoredHistoryNewestAtMs" to newest.toString(),
                ),
                requireAssertions = true,
            )
        }, HISTORY_THREAD_NAME).apply { isDaemon = true; start() }
    }

    /** ServerProbe 启用后才解析包含公开 API 类型的消费者类，保留 fixture 的加载先后顺序。 */
    private fun requireStorageSession(): Any = storageSession ?: error("第三方存储会话尚未创建")

    /** 非桥场景统一缩短采集周期，保证回退断言至少跨越一次真实采集。 */
    private fun writeFastCollectionConfiguration() {
        val configuration = java.io.File(dataFolder.parentFile, "$SERVER_PROBE_PLUGIN/config.yml")
        configuration.parentFile.mkdirs()
        configuration.writeText(
            """
            collect-period-ticks: 20
            world:
              sample-period-ticks: 20
            folia:
              observed-region-expire-seconds: 2
            """.trimIndent() + "\n"
        )
    }

    /** 通过真实 HTTP JSON-RPC 验证鉴权、原生工具、平台命令与 Arthas sc/watch。 */
    private fun verifyMcp(): Map<String, String> {
        Thread.sleep(3_000)
        // 用 HttpURLConnection 而非 java.net.http.HttpClient:后者在 Java 8 不存在,
        // 会被事件注册的成员解析触发 NoClassDefFoundError,使 harness 在旧版本服务器上注册失败。
        fun call(name: String, arguments: String = "{}"): JsonObject {
            val body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"$name\",\"arguments\":$arguments}}"
            val connection = java.net.URL("http://127.0.0.1:19876/mcp").openConnection() as java.net.HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 2_000
            connection.readTimeout = 5_000
            connection.setRequestProperty("Authorization", "Bearer e2e-secret")
            connection.setRequestProperty("Content-Type", "application/json")
            try {
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                check(connection.responseCode == java.net.HttpURLConnection.HTTP_OK) { "MCP $name HTTP 失败" }
                val rpc = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                    JsonParser.parseReader(it).asJsonObject
                }
                check(!rpc.has("error") && rpc["id"].asInt == 1) { "MCP $name 调用失败" }
                val content = rpc.getAsJsonObject("result").getAsJsonArray("content").single().asJsonObject
                check(content["type"].asString == "text") { "MCP $name 返回类型错误" }
                return JsonParser.parseString(content["text"].asString).asJsonObject
            } finally {
                connection.disconnect()
            }
        }
        // 对外门面必须对外置插件可用：本 harness 即第三方消费者身份。agent 挂载（premain 或动态）
        // 把 fat jar 泄漏进 system classpath 时，外置插件按委派链解析到 api 系统副本（静态状态从未安装），
        // 此处恒 false——该断言是 api 类加载器污染的回归守卫，覆盖全部 mcp 场景（含 premain 与动态两条挂载路径）。
        check(ServerProbeAPI.awaitAvailable(FACADE_AWAIT_MS)) { "对外门面对外置插件不可用（疑似 agent 挂载污染 system classpath）" }
        // 每条契约都登记为具名断言：区分"工具可调用"与"返回内容正确"，
        // 失败时结果文件的 assertions.failed.names 直接点名破的是哪一条。
        fun assertContract(name: String, condition: Boolean, detail: () -> String = { "" }) {
            val registered = resultWriter?.assertTrue("mcp.$name", condition, if (condition) "" else detail()) ?: condition
            if (!registered) error("MCP 契约 $name 未成立：${detail()}")
        }
        assertContract("server-status-result", call("server_status").has("latestMetricSnapshot"))
        assertContract("thread-top-result", call("thread_top").has("threads"))
        val command = call("server_command", "{\"command\":\"say mcp-e2e\"}")
        assertContract("server-command-success", command["success"]?.asBoolean == true)
        val threads = call("thread_top", "{\"nameContains\":\"nonexistent-thread-xyz\"}")
        assertContract("thread-top-filter", threads.getAsJsonArray("threads").size() == 0)
        val tail = call("log_tail", "{\"lines\":5,\"level\":\"INFO\"}")
        assertContract("log-tail-level", tail.getAsJsonArray("lines").size() <= 5 && tail.has("truncated"))
        val query = call("network_forensics_query", "{\"sinceMs\":0,\"untilMs\":9999999999999,\"limit\":5}")
        assertContract("forensics-query", query.has("records") || query["available"]?.asBoolean == false)
        assertContract("forensics-status", call("network_forensics_status").has("available"))
        val scTaskId = submitArthasTask(::call, "sc top.wcpe.mc.plugin.serverprobe.e2e.*")
        awaitArthasSuccess(::call, scTaskId, "sc")
        val watchTaskId = submitArthasTask(::call, "watch top.wcpe.mc.plugin.serverprobe.e2e.ServerProbeE2eHarnessPlugin arthasWatchTarget '{params,returnObj}' -n 1")
        triggerWatchTarget(::call, watchTaskId)
        val watchOutput = awaitArthasSuccess(::call, watchTaskId, "watch")
        assertContract("arthas-watch-recorded", watchOutput.contains(WATCH_TARGET_VALUE)) {
            "Arthas watch 未记录测试调用:${watchOutput.take(MAX_MCP_ERROR_RESPONSE_CHARS)}"
        }
        return mapOf("scTaskId" to scTaskId, "watchTaskId" to watchTaskId, "arthas" to "sc,watch")
    }

    /** 仅作为 Arthas 一次性 watch 的确定性目标；不访问 Bukkit 状态，也不改变服务器数据。 */
    fun arthasWatchTarget(value: String): String = value

    private fun submitArthasTask(call: (String, String) -> JsonObject, command: String): String {
        val task = call(
            "arthas_execute",
            "{\"command\":${jsonString(command)},\"timeoutMillis\":$ARTHAS_TASK_TIMEOUT_MILLIS}",
        )
        return task["taskId"]?.asString?.takeIf(String::isNotBlank)
            ?: error("arthas_execute 未返回任务")
    }

    /** -n 1 的 watch 仅等待一次目标调用；未完成则取消，防止测试残留增强任务。 */
    private fun triggerWatchTarget(call: (String, String) -> JsonObject, taskId: String) {
        repeat(WATCH_TRIGGER_ATTEMPTS) {
            Thread.sleep(WATCH_TRIGGER_INTERVAL_MILLIS)
            arthasWatchTarget(WATCH_TARGET_VALUE)
            val status = call("arthas_task_status", "{\"taskId\":\"$taskId\"}")["state"].asString
            if (status == "SUCCEEDED") return
            if (status == "FAILED" || status == "TIMED_OUT") error("Arthas watch 启动失败:${status.take(MAX_MCP_ERROR_RESPONSE_CHARS)}")
        }
    }

    private fun awaitArthasSuccess(call: (String, String) -> JsonObject, taskId: String, operation: String): String {
        var status = ""
        repeat(ARTHAS_STATUS_ATTEMPTS) {
            Thread.sleep(ARTHAS_STATUS_INTERVAL_MILLIS)
            status = call("arthas_task_status", "{\"taskId\":\"$taskId\"}")["state"].asString
            if (status == "SUCCEEDED") return call("arthas_task_output", "{\"taskId\":\"$taskId\"}")["content"].asString
            if (status == "FAILED" || status == "CANCELLED" || status == "TIMED_OUT") {
                error("Arthas $operation 执行失败:${status.take(MAX_MCP_ERROR_RESPONSE_CHARS)}")
            }
        }
        call("arthas_task_cancel", "{\"taskId\":\"$taskId\"}")
        error("Arthas $operation 未在限定时间完成:${status.take(MAX_MCP_ERROR_RESPONSE_CHARS)}")
    }

    private fun jsonString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** serverops 真机场景：两个真实 bot 在线，验收序列化、配置删除、封禁保护与白名单踢出。 */
    private fun startServerOpsRealtimeScenario() {
        Thread({
            runCatching { validateServerOpsRealtime() }
                .onSuccess { details -> runSync { pass("serverops 真机写动作验收通过", details) } }
                .onFailure { error ->
                    runSync { fail("serverops 真机验收失败:" + (error.message ?: error.javaClass.simpleName)) }
                }
        }, "serverprobe-e2e-serverops").apply {
            isDaemon = true
            start()
        }
    }

    /** 在真实 Paper 进程内通过生产 Provider 派发动作；所有行为断言仍回到状态所有者一侧复核。 */
    private fun validateServerOpsRealtime(): Map<String, String> {
        check(ServerProbeAPI.awaitAvailable(FACADE_AWAIT_MS)) { "ServerProbe 对外门面未就绪" }
        Thread.sleep(SERVEROPS_PROVIDER_SETTLE_MS)
        awaitServerOpsPlayers()

        val state = serverOpsDispatch("state")
        serverOpsAssert(
            "serverops-state-whitelist-capability",
            state.getSuccess() &&
                state.getOutputJson().contains("\"whitelist\"") &&
                state.getOutputJson().contains("\"hasWhitelistPermission\":true"),
            state,
        )

        val detail = serverOpsDispatch("plugin.detail", mapOf("plugin" to SERVEROPS_HARNESS_PLUGIN))
        val children = childrenObjectOf(detail.getOutputJson())
        serverOpsAssert(
            "serverops-plugin-detail-dotted-children",
            detail.getSuccess() &&
                children.contains("\"serverprobe.e2e.parent\":true") &&
                children.contains("\"serverprobe.e2e.parent.child\":true"),
            detail,
        )

        validateServerOpsConfigUnset()
        validateServerOpsWhitelistKicks()
        validateServerOpsTemporaryBanProtection()
        return mapOf(
            "players" to (SERVEROPS_BOT_ONE + "," + SERVEROPS_BOT_TWO),
            "pluginDetailChildren" to children,
        )
    }

    /** config.unset 不能只删叶子还留下空父块；这里以磁盘最终内容为准。 */
    private fun validateServerOpsConfigUnset() {
        val key = "serverops-e2e.value"
        val set = serverOpsDispatch(
            "config.set",
            mapOf("file" to "bukkit.yml", "key" to key, "value" to "real-server"),
        )
        serverOpsAssert("serverops-config-write", set.getSuccess() && set.getOutputJson().contains("\"backup\""), set)
        val bukkit = File(System.getProperty("user.dir"), "bukkit.yml")
        // 两次操作各读一次。严格加载以免格式错误被当作成功删除。
        fun loadBukkitConfig() = YamlConfiguration().apply { load(bukkit) }
        val written = loadBukkitConfig().getString(key) == "real-server"
        resultWriter?.assertTrue("serverops-config-write-on-disk", written, bukkit.path)
        check(written) { "bukkit.yml 未写入 serverops-e2e.value" }

        val unset = serverOpsDispatch("config.unset", mapOf("file" to "bukkit.yml", "key" to key))
        serverOpsAssert("serverops-config-unset", unset.getSuccess(), unset)
        val removed = loadBukkitConfig().get("serverops-e2e") == null
        resultWriter?.assertTrue("serverops-config-unset-on-disk", removed, bukkit.path)
        check(removed) { "bukkit.yml 未删除 serverops-e2e 块" }
    }

    /** 先注入真实临时封禁，再经生产动作重复封禁；原到期时间必须仍在状态所有者一侧存在。 */
    private fun validateServerOpsTemporaryBanProtection() {
        val player = SERVEROPS_BOT_ONE
        val expiresAt = Date(System.currentTimeMillis() + SERVEROPS_TEMP_BAN_DURATION_MS)
        serverOpsDispatch("player.action", mapOf("action" to "pardon", "player" to player))
        callMainThread {
            val banList = Bukkit.getBanList<org.bukkit.BanList<*>>(org.bukkit.BanList.Type.NAME) as org.bukkit.ban.ProfileBanList
            val profile = serverOpsBanProfile(player)
            banList.addBan<org.bukkit.BanEntry<com.destroystokyo.paper.profile.PlayerProfile>>(profile, "预设临时封禁", expiresAt, null)
            true
        }

        val duplicate = serverOpsDispatch(
            "player.action",
            mapOf("action" to "ban", "player" to player, "reason" to "重复封禁不应覆盖"),
        )
        serverOpsAssert(
            "serverops-ban-duplicate-noop",
            duplicate.getSuccess() && duplicate.getOutputJson().contains("\"changed\":false"),
            duplicate,
        )

        val preserved = callMainThread {
            val banList = Bukkit.getBanList<org.bukkit.BanList<*>>(org.bukkit.BanList.Type.NAME) as org.bukkit.ban.ProfileBanList
            val expiration = banList.getBanEntry<org.bukkit.BanEntry<com.destroystokyo.paper.profile.PlayerProfile>>(serverOpsBanProfile(player))?.expiration
            val kept = expiration != null && expiration.time >= expiresAt.time
            kept
        }
        val pardon = serverOpsDispatch("player.action", mapOf("action" to "pardon", "player" to player.lowercase()))
        serverOpsAssert("serverops-ban-pardon-case-insensitive", pardon.getSuccess(), pardon)
        val cleared = callMainThread {
            Bukkit.getBanList<org.bukkit.BanList<*>>(org.bukkit.BanList.Type.NAME)
                .banEntries.none { it.target.equals(player, ignoreCase = true) }
        }
        resultWriter?.assertTrue("serverops-ban-expiration-preserved", preserved, player)
        resultWriter?.assertTrue("serverops-ban-case-pardon-on-disk", cleared, player)
        check(preserved) { "重复封禁覆盖了原临时封禁到期时间" }
        check(cleared) { "大小写不同的解封请求未移除原封禁" }
    }

    /** 两个 bot 一个入白名单一个不入：enable 踢后者，remove 再踢前者，回执与在线状态双重核对。 */
    private fun validateServerOpsWhitelistKicks() {
        resetServerOpsWhitelist()
        val add = serverOpsDispatch("whitelist.update", mapOf("action" to "add", "player" to SERVEROPS_BOT_ONE))
        serverOpsAssert("serverops-whitelist-add", add.getSuccess(), add)

        val opSecond = serverOpsDispatch("player.action", mapOf("action" to "op", "player" to SERVEROPS_BOT_TWO))
        serverOpsAssert("serverops-whitelist-prepare-op", opSecond.getSuccess(), opSecond)
        val enable = serverOpsDispatch("whitelist.update", mapOf("action" to "enable"))
        serverOpsAssert(
            "serverops-whitelist-enable-keeps-unlisted-op",
            enable.getSuccess() && !enable.getOutputJson().contains(SERVEROPS_BOT_TWO),
            enable,
        )
        val opStillOnline = callMainThread { Bukkit.getPlayerExact(SERVEROPS_BOT_TWO) != null }
        resultWriter?.assertTrue("serverops-whitelist-op-stays-online", opStillOnline, SERVEROPS_BOT_TWO)
        check(opStillOnline) { "未列名 OP 被白名单启用误踢" }

        val deopSecond = serverOpsDispatch("player.action", mapOf("action" to "deop", "player" to SERVEROPS_BOT_TWO))
        serverOpsAssert("serverops-whitelist-prepare-deop", deopSecond.getSuccess(), deopSecond)
        serverOpsDispatch("whitelist.update", mapOf("action" to "disable"))
        val reenable = serverOpsDispatch("whitelist.update", mapOf("action" to "enable"))
        serverOpsAssert(
            "serverops-whitelist-enable-kicks-unlisted",
            reenable.getSuccess() && reenable.getOutputJson().contains("\"kicked\":[\"" + SERVEROPS_BOT_TWO + "\"]"),
            reenable,
        )
        assertPlayerOffline(SERVEROPS_BOT_TWO, "serverops-whitelist-enable-offline")
        val firstStillOnline = callMainThread { Bukkit.getPlayerExact(SERVEROPS_BOT_ONE) != null }
        resultWriter?.assertTrue("serverops-whitelist-keeps-listed-player", firstStillOnline, SERVEROPS_BOT_ONE)
        check(firstStillOnline) { "已入白名单的玩家被误踢" }

        val remove = serverOpsDispatch("whitelist.update", mapOf("action" to "remove", "player" to SERVEROPS_BOT_ONE))
        serverOpsAssert(
            "serverops-whitelist-remove-kicks-revoked",
            remove.getSuccess() && remove.getOutputJson().contains("\"kicked\":[\"" + SERVEROPS_BOT_ONE + "\"]"),
            remove,
        )
        assertPlayerOffline(SERVEROPS_BOT_ONE, "serverops-whitelist-remove-offline")

        val disable = serverOpsDispatch("whitelist.update", mapOf("action" to "disable"))
        serverOpsAssert("serverops-whitelist-cleanup-disable", disable.getSuccess(), disable)
    }

    /** 场景目录可能被上次失败复用；先把白名单开关与名单回到干净基线。 */
    private fun resetServerOpsWhitelist() {
        callMainThread {
            Bukkit.setWhitelist(false)
            Bukkit.getWhitelistedPlayers().toList().forEach { it.setWhitelisted(false) }
            true
        }
    }

    private fun awaitServerOpsPlayers() {
        val deadline = System.currentTimeMillis() + SERVEROPS_PLAYER_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (serverOpsPlayers.contains(SERVEROPS_BOT_ONE) && serverOpsPlayers.contains(SERVEROPS_BOT_TWO)) return
            Thread.sleep(SERVEROPS_POLL_MS)
        }
        error("serverops 场景未等到两个真实 bot 入服：" + serverOpsPlayers.joinToString(","))
    }

    private fun assertPlayerOffline(player: String, assertion: String) {
        val deadline = System.currentTimeMillis() + SERVEROPS_ACTION_WAIT_MS
        var offline = false
        while (System.currentTimeMillis() < deadline) {
            if (!callMainThread { Bukkit.getPlayerExact(player) != null }) {
                offline = true
                break
            }
            Thread.sleep(SERVEROPS_POLL_MS)
        }
        resultWriter?.assertTrue(assertion, offline, player)
        check(offline) { player + " 被撤销白名单后仍在线" }
    }

    /** 在主线程读写 Bukkit 状态，并等待返回值；serverops 派发线程不得直接碰状态所有者。 */
    private fun <T : Any> callMainThread(action: () -> T): T {
        if (Bukkit.isPrimaryThread()) return action()
        val latch = CountDownLatch(1)
        val value = AtomicReference<T?>(null)
        val failure = AtomicReference<Throwable?>(null)
        runSync {
            runCatching { value.set(action()) }.onFailure { failure.set(it) }
            latch.countDown()
        }
        check(latch.await(SERVEROPS_ACTION_WAIT_MS, TimeUnit.MILLISECONDS)) { "主线程状态读取超时" }
        failure.get()?.let { throw it }
        return requireNotNull(value.get()) { "主线程状态读取未返回值" }
    }

    private fun serverOpsBanProfile(player: String): org.bukkit.profile.PlayerProfile {
        val offline = Bukkit.getOfflinePlayer(player)
        return Bukkit.createPlayerProfile(offline.uniqueId, offline.name ?: player)
    }

    /** `children` 的值是平铺布尔对象，取到第一个右括号即可；失败时返回空串让主断言给出原始回执。 */
    private fun childrenObjectOf(output: String): String {
        val start = output.indexOf("\"children\":{")
        if (start < 0) return ""
        val end = output.indexOf('}', start)
        return if (end < 0) "" else output.substring(start, end + 1)
    }

    private fun serverOpsDispatch(action: String, payload: Map<String, Any> = emptyMap()): ActionResult =
        ServerProbeAPI.businessHost().dispatch(
            ActionRequest.of("serverops", action, payload, "serverops-realtime-" + action, null),
        )

    /** 登记机器断言后再硬失败，结果文件里既有一行断言也有可读回执。 */
    private fun serverOpsAssert(name: String, passed: Boolean, result: ActionResult) {
        val evidence = "success=" + result.getSuccess() +
            " code=" + result.getErrorCode() +
            " message=" + result.getErrorMessage() +
            " output=" + result.getOutputJson().take(SERVEROPS_EVIDENCE_CHARS)
        resultWriter?.assertTrue(name, passed, evidence)
        check(passed) { name + " 未通过：" + evidence }
    }

    /** 注册仅测试的 e2e Provider，再由回环 fixture 走真实桥协议下发命令。 */
    private fun startBridgeScenario() {
        runCatching {
            val activeFixture = checkNotNull(bridgeFixture) { "协议 fixture 未启动" }
            registerBusinessProvider()
            activeFixture.openCommands()
            awaitFixture(
                activeFixture,
                BRIDGE_FIXTURE_TIMEOUT_SECONDS,
                "协议 fixture 完成 业务链路验收",
                "协议 fixture 验收失败",
            )
        }.onFailure {
            fail("启动业务桥验收失败:${it.message}")
        }
    }

    /**
     * 帧分片场景：注册同一个 Provider（多一个 `big` 动作），由 fixture 下发大回执命令。
     *
     * 判定全部发生在 fixture 侧（按 groupId 重组 + 逐项断言），这里只负责把结论落成结果文件。
     */
    private fun startChunkScenario() {
        runCatching {
            val activeFixture = checkNotNull(chunkFixture) { "分片 fixture 未启动" }
            registerBusinessProvider()
            activeFixture.openCommands()
            awaitFixture(
                activeFixture,
                CHUNK_FIXTURE_TIMEOUT_SECONDS,
                "协议 fixture 完成 帧分片验收",
                "协议 fixture 分片验收失败",
            )
        }.onFailure {
            fail("启动帧分片验收失败:${it.message}")
        }
    }

    /**
     * 事件主题订阅场景：注册 Provider 后由 fixture 下发 `core.subscribe`，再触发三条可靠业务事件。
     *
     * 判定全部发生在 fixture 侧（命中/未命中/未声明三类 + `filteredOut` 计数），
     * 这里只负责把结论落成结果文件。
     */
    private fun startTopicScenario() {
        runCatching {
            val activeFixture = checkNotNull(topicFixture) { "主题订阅 fixture 未启动" }
            registerBusinessProvider()
            activeFixture.openCommands()
            awaitFixture(
                activeFixture,
                TOPIC_FIXTURE_TIMEOUT_SECONDS,
                "协议 fixture 完成 事件主题订阅验收",
                "协议 fixture 主题订阅验收失败",
            )
        }.onFailure {
            fail("启动事件主题订阅验收失败:${it.message}")
        }
    }

    /** fixture 等待可能跨越 Provider 超时，必须放后台线程，绝不占服务器主线程。 */
    private fun awaitFixture(
        activeFixture: WebSocketFixtureServer,
        timeoutSeconds: Long,
        successMessage: String,
        failureMessage: String,
        /** 证据落地前的附加校验：可增补证据，抛异常即判定失败。默认原样通过。 */
        validate: (Map<String, String>) -> Map<String, String> = { it },
        /** 该场景断言在证据表里的键前缀（各场景 payload 对象自持，默认沿用健康状态场景的那份）。 */
        assertPrefix: String = HealthFixturePayload.ASSERT_PREFIX,
    ) {
        Thread({
            runCatching { validate(activeFixture.awaitEvidence(timeoutSeconds)) }
                .onSuccess { evidence -> runSync { passScenario(successMessage, evidence, assertPrefix) } }
                .onFailure { error -> runSync { fail("$failureMessage:${error.message}") } }
        }, "serverprobe-e2e-fixture-await").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 把 fixture 的逐项断言转登进结果文件，再按汇总结果落 PASS。
     *
     * fixture 无法直接持有 [ScenarioResultWriter]（它在探针那一侧，两者只通过桥通信），
     * 因此约定：证据表里以 `<场景>FixturePayload.ASSERT_PREFIX` 开头的键是断言结果。
     * 这样一来 `assertions.total/passed` 是**逐项断言汇总**出来的，而"跑完即 PASS"不再可能——
     * 任何一条断言没被登记，计数就会露出来。
     */
    private fun passScenario(
        message: String,
        evidence: Map<String, String>,
        prefix: String = HealthFixturePayload.ASSERT_PREFIX,
    ) {
        val (assertions, details) = evidence.entries.partition { it.key.startsWith(prefix) }
        assertions.forEach { (key, value) ->
            val name = key.removePrefix(prefix)
            resultWriter?.assertTrue(name, value == ASSERT_PASSED_VALUE, value)
        }
        // 证据驱动场景必须至少登记一条断言：前缀写错时证据会全落进 details，
        // 若此时仍写 PASS，“跑完即通过”的假阳性就又回来了（要求真断言）。
        pass(message, details.associate { it.key to it.value }, requireAssertions = true)
    }

    /**
     * 通过 ServerProbe 对外门面自注册业务域——这正是/要验证的第三方路径。
     *
     * 不再钻探针运行期容器：门面是 static volatile + register，探针 @PostConstruct 装配后即可用，
     * 无需反射，也无需把测试 Provider 放进生产产物。
     */
    /**
     * Provider 健康状态场景：注册正常 / 抛异常 / 卡死三个域，再由 fixture 下发 `core.business_status`。
     *
     * 判定全部发生在 fixture 侧（三域区分呈现 + 整段 success + 查询不派发），
     * harness 只额外核对**Provider 侧**的派发计数：回执里的 `dispatch.total` 是探针的统计，
     * 而这里数的是"我们的 `dispatch()` 到底有没有被调用过"，两者互为独立证据。
     */
    private fun startHealthScenario() {
        runCatching {
            val activeFixture = checkNotNull(healthFixture) { "健康状态 fixture 未启动" }
            registerHealthProviders()
            activeFixture.openCommands()
            awaitFixture(
                activeFixture,
                HEALTH_FIXTURE_TIMEOUT_SECONDS,
                "协议 fixture 完成 Provider 健康状态验收",
                "协议 fixture 健康状态验收失败",
                ::verifyNoProviderDispatch,
            )
        }.onFailure {
            fail("启动健康状态验收失败:${it.message}")
        }
    }

    /**
     * 证据落地前的最后一道校验：三个 Provider 的 `dispatch()` 一次都没被调用过。
     *
     * 为什么不只依赖回执里的 `dispatch.total`：那是探针自己的计数，理论上可能因实现缺陷而漏记；
     * 在 Provider 内计数则是**从被调用方看**的独立事实。两者都为 0 才真正说明查询路径不派发。
     */
    private fun verifyNoProviderDispatch(evidence: Map<String, String>): Map<String, String> {
        val dispatched = healthDispatchedDomains.toList().sorted()
        check(dispatched.isEmpty()) { "查询路径触发了业务派发:$dispatched" }
        return evidence + mapOf("providerDispatchCalls" to healthDispatches.get().toString())
    }

    /**
     * 配置重载通知场景：注册精确 / 目录前缀 / 拒绝三个监听器，再由 fixture 下发 `core.config_reload`。
     *
     * 判定全部发生在 fixture 侧（回执结构 + `costMs` + 监听器真实调用计数），这里只负责把结论
     * 落成结果文件，并额外核对监听器的**累计**调用次数——它与 fixture 读到的计数同源，
     * 但作为落地前的最后一道门，仍值得独立断一次（多一次调用就说明有路径被重复通知）。
     */
    private fun startReloadScenario() {
        runCatching {
            val activeFixture = checkNotNull(reloadFixture) { "配置重载 fixture 未启动" }
            registerReloadListeners()
            activeFixture.openCommands()
            awaitFixture(
                activeFixture,
                RELOAD_FIXTURE_TIMEOUT_SECONDS,
                "协议 fixture 完成 配置重载验收",
                "协议 fixture 配置重载验收失败",
                ::verifyReloadListenerTotals,
                ReloadFixturePayload.ASSERT_PREFIX,
            )
        }.onFailure {
            fail("启动配置重载验收失败:${it.message}")
        }
    }

    /**
     * 托管模式场景：fixture 扮演**身份文件驱动的控制面**，逐项验收托管链路。
     *
     * 判定全部发生在 fixture 侧（hello 托管位与能力位 / 配置下发应用 / 周期指标推送 / 状态上报 /
     * 按需推送回执 / 托管下零监听），这里只负责把结论落成结果文件。
     */
    private fun startManagedScenario() {
        runCatching {
            val activeFixture = checkNotNull(managedFixture) { "托管 fixture 未启动" }
            awaitFixture(
                activeFixture,
                MANAGED_FIXTURE_TIMEOUT_SECONDS,
                "托管 fixture 完成 配置下发与指标推送验收",
                "托管 fixture 验收失败",
                assertPrefix = ManagedConfigFixture.ASSERT_PREFIX,
            )
        }.onFailure {
            fail("启动托管模式验收失败:${it.message}")
        }
    }

    /**
     * 累计调用次数必须与逐条命令推导出的期望值一致（推导见 [ReloadFixtureState.EXPECTED_CALLS]）。
     *
     * 这条断言的分量在于"**恰好**"：少了说明有通知没送达，多了说明同一路径被重复通知或
     * 一次事件被拆成多次回调（§3.1 要求一次回调覆盖该监听器的全部命中路径）。
     */
    private fun verifyReloadListenerTotals(evidence: Map<String, String>): Map<String, String> {
        val totals = reloadState.snapshot()
        check(totals == ReloadFixtureState.EXPECTED_CALLS) {
            "监听器累计调用次数不符:期望 ${ReloadFixtureState.EXPECTED_CALLS},实际 $totals"
        }
        return evidence + mapOf(
            "listenerCallsExact" to totals.exact.toString(),
            "listenerCallsPrefix" to totals.prefix.toString(),
            "listenerCallsReject" to totals.reject.toString(),
        )
    }

    /** 注册三个监听器；顺序即派发顺序，与 `EXPECTED_CALLS` 的推导无关（各自独立计数）。 */
    private fun registerReloadListeners() {
        check(server.pluginManager.getPlugin(SERVER_PROBE_PLUGIN) != null) { "未找到 ServerProbe 插件" }
        check(ServerProbeAPI.awaitAvailable(FACADE_AWAIT_MS)) {
            "ServerProbe 对外门面未在 ${FACADE_AWAIT_MS}ms 内就绪（探针装配失败？）"
        }
        reloadHandles += registerReloadListener(ExactPathReloadListener())
        reloadHandles += registerReloadListener(PrefixReloadListener())
        reloadHandles += registerReloadListener(RejectingReloadListener())
    }

    /** 注册单个监听器，并校验句柄真的生效（注册被拒必须当场暴露，否则场景只是在等超时）。 */
    private fun registerReloadListener(listener: ConfigReloadListener): Registration {
        val handle = ServerProbeAPI.configReloads().register(listener)
        check(handle.getActive()) {
            "配置重载监听器 ${listener.javaClass.name} 注册失败：${handle.getInactiveReason()} ${handle.getInactiveDetail()}"
        }
        return handle
    }

    /**
     * 精确路径监听器：只关心 `plugins/ReloadFixture/ok.yml`，返回不带任何自报字段的 `ok()`。
     *
     * 不自报字段是刻意的：同一路径还会被 [PrefixReloadListener] 命中，由后者上报三个自报字段。
     * 两个监听器都不报的路径不会出现在 `applied` 里（§3.7），因此这里不能"顺手也报一个"。
     */
    private inner class ExactPathReloadListener : ConfigReloadListener {

        override fun watchedPaths(): Collection<String> = listOf(ReloadFixturePayload.EXACT_PATH)

        override fun onConfigReload(event: ConfigReloadEvent): ConfigReloadResult {
            reloadState.exactCalls.incrementAndGet()
            reloadState.exactLastMatched = event.matchedPaths
            return ConfigReloadResult.ok()
        }

        override fun toString(): String = "ServerProbeE2eReloadListener(exact)"
    }

    /**
     * 目录前缀监听器：覆盖 `plugins/ReloadFixture/` 下任意层级，返回带自定义 detail 与三个
     * 自报字段的 `ok()`。
     *
     * ## 为什么对 `partial.yml` 只上报 `count`
     * §3.7 规定 `applied` 里"缺省该键表示未上报，不要写 0"，而 `count=0` 又是合法事实。
     * 要同时验证这两点，必须有一个"只报一部分字段"的路径：它在独立的一次请求里被命中，
     * 于是该路径的 `applied` 只有 `count: 0`，`md5`/`version` 两个键整个不出现。
     */
    private inner class PrefixReloadListener : ConfigReloadListener {

        override fun watchedPaths(): Collection<String> = listOf(ReloadFixturePayload.PREFIX)

        override fun onConfigReload(event: ConfigReloadEvent): ConfigReloadResult {
            reloadState.prefixCalls.incrementAndGet()
            reloadState.prefixLastMatched = event.matchedPaths
            reloadState.prefixLastRequested = event.requestedPaths
            reloadState.prefixLastFullReload = event.fullReload
            val result = ConfigReloadResult.ok(ReloadFixturePayload.DETAIL_JSON)
            if (event.matchedPaths.contains(ReloadFixturePayload.PARTIAL_PATH)) {
                return result.withAppliedCount(ReloadFixturePayload.PARTIAL_COUNT)
            }
            return result
                .withAppliedMd5(ReloadFixturePayload.MD5)
                .withAppliedVersion(ReloadFixturePayload.VERSION)
                .withAppliedCount(ReloadFixturePayload.COUNT)
        }

        override fun toString(): String = "ServerProbeE2eReloadListener(prefix)"
    }

    /**
     * 拒绝监听器：只关心 `plugins/ReloadFixture/reject.yml`，明确返回 `PLUGIN_REJECTED`。
     *
     * 只声明这一条精确路径是必须的：一次回调的结果作用于它的**全部** `matchedPaths`，
     * 若它也声明前缀，拒绝就会把同一次请求里的成功路径一并判失败。
     */
    private inner class RejectingReloadListener : ConfigReloadListener {

        override fun watchedPaths(): Collection<String> = listOf(ReloadFixturePayload.REJECT_PATH)

        override fun onConfigReload(event: ConfigReloadEvent): ConfigReloadResult {
            reloadState.rejectCalls.incrementAndGet()
            return ConfigReloadResult.failed(
                ConfigReloadErrorCode.PLUGIN_REJECTED,
                ReloadFixturePayload.REJECT_MESSAGE,
            )
        }

        override fun toString(): String = "ServerProbeE2eReloadListener(reject)"
    }

    /**
     * 按**字典序**注册三个域：正常 → 抛异常 → 卡死。
     *
     * 顺序不能随意：刷新线程按域名字典序逐个 probe，而 probe 池是单线程且有界队列。
     * 卡死域一旦排在最前，唯一 probe 线程会被它占住，另外两个域本轮直接跳过，
     * "三域区分呈现"就永远等不出来。域名前缀 `a`/`b`/`c` 已把这条约束固化（见 HealthFixturePayload）。
     */
    private fun registerHealthProviders() {
        check(server.pluginManager.getPlugin(SERVER_PROBE_PLUGIN) != null) { "未找到 ServerProbe 插件" }
        check(ServerProbeAPI.awaitAvailable(FACADE_AWAIT_MS)) {
            "ServerProbe 对外门面未在 ${FACADE_AWAIT_MS}ms 内就绪（探针装配失败？）"
        }
        healthHandles += registerHealthProvider(HealthyProvider())
        healthHandles += registerHealthProvider(ThrowingProvider())
        healthHandles += registerHealthProvider(StuckProvider())
    }

    /** 注册单个健康场景 Provider，并校验句柄真的生效（注册失败必须当场暴露）。 */
    private fun registerHealthProvider(provider: BusinessProvider): Registration {
        val handle = ServerProbeAPI.businessHost().register(provider)
        check(handle.getActive()) {
            "业务域 ${provider.domain()} 注册失败：${handle.getInactiveReason()} ${handle.getInactiveDetail()}"
        }
        return handle
    }

    /** 健康场景 Provider 的公共实现：manifest 与 dispatch 行为一致，只有 `health()` 各自覆写。 */
    private abstract inner class HealthStubProvider : BusinessProvider {

        override fun manifest(): DomainManifest = manifestOf(domain(), HEALTH_ACTIONS)

        /**
         * 三个域都不该被派发：这里既计数又留痕，任何一次调用都会让场景失败。
         *
         * 返回成功而不是失败，避免"派发被记为失败"这类副作用掩盖真实违约——
         * 本场景要证明的是"一次都没派发"，不是"派发了但失败了"。
         */
        override fun dispatch(request: ActionRequest): ActionResult {
            healthDispatches.incrementAndGet()
            healthDispatchedDomains += domain()
            return ActionResult.ok(request.payloadJson)
        }

        override fun toString(): String = "ServerProbeE2eHealthProvider(${domain()})"
    }

    /** 正常域：`health()` 恒报可用。 */
    private inner class HealthyProvider : HealthStubProvider() {
        override fun domain(): String = HealthFixturePayload.OK_DOMAIN

        override fun health(): ProviderHealth = ProviderHealth.available()
    }

    /** 抛异常域：`health()` 直接抛，探针必须兜住并转成该域的 DEGRADED，绝不影响其它域。 */
    private inner class ThrowingProvider : HealthStubProvider() {
        override fun domain(): String = HealthFixturePayload.THROW_DOMAIN

        override fun health(): ProviderHealth = throw IllegalStateException(HealthFixturePayload.THROW_MESSAGE)
    }

    /**
     * 卡死域：`health()` **真阻塞**远超 `bridge.health.timeout-ms`，且刻意不响应中断。
     *
     * ## 为什么不能用 `Thread.sleep` 一把睡完
     * 超时后探针会 `future.cancel(true)` 打断这次调用。若睡眠被中断后立刻返回，
     * 这个域就变成"答得慢但最终答了"，掩盖了"不可中断地卡住"这一真实形态
     * （规格 §6 风险 2 登记的上限正是它）。因此中断被显式吞掉，继续睡到自己的截止时刻。
     *
     * ## 为什么用睡眠而不是自旋
     * 自旋会白烧一个 CPU 核，在真机 E2E 上会污染其它场景的时序观测；睡眠同样"不可中断"，
     * 但不产生额外负载。
     */
    private inner class StuckProvider : HealthStubProvider() {
        override fun domain(): String = HealthFixturePayload.STUCK_DOMAIN

        override fun health(): ProviderHealth {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HealthFixturePayload.STUCK_BLOCK_MS)
            while (System.nanoTime() < deadline) {
                try {
                    Thread.sleep(HealthFixturePayload.STUCK_POLL_MS)
                } catch (_: InterruptedException) {
                    // 刻意忽略：模拟不可中断的第三方 health()，这正是规格登记过的卡死形态。
                }
            }
            return ProviderHealth.available()
        }
    }

    private fun registerBusinessProvider() {
        check(server.pluginManager.getPlugin(SERVER_PROBE_PLUGIN) != null) { "未找到 ServerProbe 插件" }
        check(ServerProbeAPI.awaitAvailable(FACADE_AWAIT_MS)) {
            "ServerProbe 对外门面未在 ${FACADE_AWAIT_MS}ms 内就绪（探针装配失败？）"
        }
        val handle = ServerProbeAPI.businessHost().register(E2eBusinessProvider())
        check(handle.getActive()) {
            "业务域 $E2E_DOMAIN 注册失败：${handle.getInactiveReason()} ${handle.getInactiveDetail()}"
        }
        businessHandle = handle
        registerLegacyProvider()
    }

    /**
     * 同时注册一个**旧契约**域（向后兼容的真机验证）。
     *
     * 单元测试只能证明 BusinessHostImpl 的分类逻辑，prove 不了「旧插件换成新 jar 后仍能被注册」——
     * 那正是这次改造最可能踩坏的地方（第三方插件不会同步升级）。注册成功后由 fixture 断言
     * 聚合 manifest 里该域存在且 `specDeclared` 为 false。
     */
    private fun registerLegacyProvider() {
        val handle = ServerProbeAPI.businessHost().registerLegacy(LegacyE2eBusinessProvider())
        check(handle.getActive()) {
            "旧契约业务域 $LEGACY_DOMAIN 注册失败：${handle.getInactiveReason()} ${handle.getInactiveDetail()}"
        }
        legacyBusinessHandle = handle
    }

    /** 解注册走句柄 close，验证「陈旧句柄不得误删后来注册的同域 Provider」这条保护。 */
    private fun unregisterBusinessProvider() {
        businessHandle?.close()
        businessHandle = null
        legacyBusinessHandle?.close()
        legacyBusinessHandle = null
        healthHandles.forEach { it.close() }
        healthHandles.clear()
        reloadHandles.forEach { it.close() }
        reloadHandles.clear()
    }

    /** e2e 业务域实现：真实实现 api 契约，因此同时验证契约本身能否被第三方落地。 */
    private inner class E2eBusinessProvider : BusinessProvider {
        override fun domain(): String = E2E_DOMAIN

        override fun manifest(): DomainManifest = manifestOf(E2E_DOMAIN, E2E_ACTIONS)

        /** 成功、失败、阻塞与事件均在真实 BusinessHost 线程池内执行，不切主线程。 */
        override fun dispatch(request: ActionRequest): ActionResult =
            dispatchE2e(request.action, request.payloadJson)

        override fun toString(): String = "ServerProbeE2eProvider"
    }

    /**
     * 旧契约（形态）域：`implements LegacyBusinessProvider`，裸 Map manifest + 双字符串 dispatch。
     *
     * 它是「第三方插件只把 `implements BusinessProvider` 改了一个词」的真实形态，
     * 因此能证明向后兼容不是文档承诺而是可运行的事实。
     */
    private inner class LegacyE2eBusinessProvider : LegacyBusinessProvider {
        override fun domain(): String = LEGACY_DOMAIN

        override fun manifest(): Map<String, Any> =
            mapOf(LegacyBusinessProvider.ACTIONS_KEY to listOf("echo"))

        override fun dispatch(action: String, payloadJson: String): BridgeCommandResult =
            if (action == "echo") {
                BridgeCommandResult.ok(payloadJson)
            } else {
                BridgeCommandResult.fail("旧契约 fixture 不支持该动作：$action")
            }

        override fun toString(): String = "ServerProbeE2eLegacyProvider"
    }

    /**
     * 构造本 fixture 的清单（强类型）。
     *
     * 动作清单来自既有常量，风险统一声明为 `WRITE`：E2E 关注的是"命令能否完整往返"，
     * 而不是"这个动作有多危险"；声明 READ 会让发布方误以为这些 fixture 动作是只读的。
     */
    private fun manifestOf(domain: String, actions: List<String>): DomainManifest = DomainManifest.of(
        domain,
        domain,
        "ServerProbe E2E fixture 的业务域",
        actions.map { ActionSpec.of(it, "", RiskLevel.WRITE, false, null, null, null) },
        mapOf("fixture" to "true"),
    )

    /** 业务结果仅由 Provider 产生，fixture 只验证真实回执，不伪造成功。 */
    private fun dispatchE2e(action: String, payload: String): ActionResult = when (action) {
        // 主题订阅场景：一次命令发出三条可靠事件，回执 output 携带三者的受理结果。
        TopicFixturePayload.ACTION_EMIT_TOPIC -> emitTopicEvents()
        ACTION_FAIL -> ActionResult.fail("FIXTURE_FAILURE", "fixture failure")
        // 约 1 MiB 的确定性载荷：用来触发真实分片（阈值远小于它）。
        ACTION_BIG -> ActionResult.ok(ChunkFixturePayload.text)
        ACTION_SLOW -> {
            Thread.sleep(PROVIDER_DELAY_MS)
            ActionResult.ok(payload)
        }
        ACTION_EMIT -> {
            emitBusinessEventViaCore()
            ActionResult.ok("emitted")
        }
        else -> ActionResult.ok(payload)
    }

    /**
     * 一次性发出三条**可靠**业务事件，作为主题过滤的唯一触发点。
     *
     * ## 为什么三条都走 `emitReliable`
     * 规格 §3.5 规定"被主题滤镜丢弃"仍返回 `true`。若"未命中"那条走 `emit`（可丢），
     * 返回 `true` 也可能来自 best-effort 的宽松语义，就无法证明"没上行"是滤镜判定而非通道丢弃。
     * 三条都不可丢 + 都带非空 `dedupKey`（规格 §3.3 的硬性要求），回执里的三个 `true` 只能解释为已受理。
     *
     * ## 为什么用对外门面而不是 core 内部反射
     * 这正是第三方 Provider 的真实路径（把 `BusinessEventSink` 定为唯一对外类型）：
     * E2E 顺带验证门面可用，且门面代理在探针未就绪时返回 `false`，这里会立刻暴露成断言失败。
     */
    private fun emitTopicEvents(): ActionResult {
        val sink = ServerProbeAPI.eventSink()
        val hit = sink.emitReliable(
            TopicFixturePayload.DOMAIN,
            TopicFixturePayload.HIT_DEDUP_KEY,
            TopicFixturePayload.HIT_TOPIC,
            topicFields(TopicFixturePayload.PURPOSE_HIT, TopicFixturePayload.HIT_TOPIC),
        )
        val miss = sink.emitReliable(
            TopicFixturePayload.DOMAIN,
            TopicFixturePayload.MISS_DEDUP_KEY,
            TopicFixturePayload.MISS_TOPIC,
            topicFields(TopicFixturePayload.PURPOSE_MISS, TopicFixturePayload.MISS_TOPIC),
        )
        // 未声明主题：topic 传 null（= 帧上没有 topic 字段），有订阅时仍必须放行。
        val untopiced = sink.emitReliable(
            TopicFixturePayload.DOMAIN,
            TopicFixturePayload.UNTOPICED_DEDUP_KEY,
            null,
            mapOf(TopicFixturePayload.PURPOSE_FIELD to TopicFixturePayload.PURPOSE_UNTOPICED),
        )
        return ActionResult.ok("hit=$hit;miss=$miss;untopiced=$untopiced")
    }

    /** 事件结构化字段：`purpose` 标记用途，`declared` 自行声明主题（供 fixture 核对同源同值）。 */
    private fun topicFields(purpose: String, topic: String): Map<String, String> = mapOf(
        TopicFixturePayload.PURPOSE_FIELD to purpose,
        TopicFixturePayload.DECLARED_FIELD to topic,
    )

    /**
     * 业务事件上行。
     *
     * 事件上报的对外门面（eventSink）属于尚未落地；在此之前只能走 core 内部的
     * BridgeClient.emitBusinessEvent。这段反射是临时通道，待落地后改为门面调用并删除
     * 本方法与 BRIDGE_CLIENT_CLASS / CONTAINER_CLASS 两个常量。
     */
    private fun emitBusinessEventViaCore() {
        val probe = checkNotNull(server.pluginManager.getPlugin(SERVER_PROBE_PLUGIN)) { "未找到 ServerProbe 插件" }
        val loader = probe.javaClass.classLoader
        val container = loader.loadClass(CONTAINER_CLASS).getField("INSTANCE").get(null)
        val bridge = checkNotNull(
            container.javaClass.getMethod("getBean", Class::class.java, String::class.java)
                .invoke(container, loader.loadClass(BRIDGE_CLIENT_CLASS), null),
        ) { "桥客户端尚未就绪" }
        loader.loadClass(BRIDGE_CLIENT_CLASS)
            .getMethod("emitBusinessEvent", String::class.java, String::class.java, Map::class.java)
            .invoke(bridge, E2E_DOMAIN, EVENT_DEDUP_KEY, mapOf("kind" to "emitted"))
    }

    private fun resolveResultFile() = java.io.File(System.getenv(RESULT_FILE_ENV) ?: error("缺少 mc-testkit 结果文件路径"))

    /** Folia 走全局区域调度器，Paper 保持 Bukkit 调度器，避免桩触发不支持的全局调度。 */
    private fun runLater(task: () -> Unit) = runLater(CHECK_DELAY_TICKS, task)

    private fun runLater(delayTicks: Long, task: () -> Unit) {
        if (!isFoliaServer) {
            server.scheduler.runTaskLater(this, Runnable { task() }, delayTicks)
            return
        }
        // 直编译期调用：paper-api 自带 GlobalRegionScheduler，非 Folia 服务器走不到这里
        // （JVM 延迟链接保证 invokeinterface 只在执行时解析）。
        server.globalRegionScheduler.runDelayed(this, Consumer<ScheduledTask> { task() }, maxOf(1L, delayTicks))
    }

    private fun runSync(task: () -> Unit) {
        if (!isFoliaServer) {
            server.scheduler.runTask(this, Runnable { task() })
            return
        }
        server.globalRegionScheduler.run(this, Consumer<ScheduledTask> { task() })
    }

    /** 当前运行端是否为 Folia（平台门探测，与 taboolib `Folia.isFolia` 同口径）。 */
    private val isFoliaServer: Boolean by lazy {
        runCatching {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer", false, javaClass.classLoader)
        }.isSuccess
    }

    /**
     * 收尾并写 PASS。
     *
     * @param message 结果文案。
     * @param details 附加详情。
     * @param requireAssertions 是否要求至少一条断言（证据驱动场景传 true，否则前缀写错也能“零断言通过”）。
     */
    private fun pass(message: String, details: Map<String, String>, requireAssertions: Boolean = true) {
        if (completed.compareAndSet(false, true)) {
            stopFoliaRegionTasks()
            resultWriter?.finish(message, details, allowZeroAssertions = !requireAssertions)
            runLater { server.shutdown() }
        }
    }

    private fun fail(message: String) {
        if (completed.compareAndSet(false, true)) {
            stopFoliaRegionTasks()
            logger.severe(message)
            resultWriter?.fail(message)
            runLater { server.shutdown() }
        }
    }

    private enum class E2eScenario(vararg val ids: String) {
        READ_API("read-api"),
        INCISION_STARTUP("incision-startup"),
        STORAGE_SPI("storage-spi"),
        BRIDGE_FIXTURE("bridge-fixture"),
        CHUNK_FIXTURE("chunk-fixture"),
        TOPIC_FIXTURE("topic-fixture"),
        HEALTH_FIXTURE("health-fixture"),
        RELOAD_FIXTURE("reload-fixture"),
        MANAGED_CONFIG("managed-config"),
        // 版本矩阵：同一套托管断言换后端（1.8 锁 Java 8，1.21 用默认 JDK）。
        MANAGED_CONFIG_PAPER188("managed-config-paper188"),
        MANAGED_CONFIG_PAPER1211("managed-config-paper1211"),
        // 控制面拒绝凭据：握手头两次回 401/403，之后再正常升级（验证不降级 + 能恢复）。
        MANAGED_AUTH_REJECT("managed-auth-reject"),
        // 这些场景由专属夹具验收，通用后端桩不介入；逐一列出以免吞掉拼错的场景名。
        DEDICATED_HARNESS(
            "managed-config-bungee",
            "managed-config-velocity",
            "network-forensics-folia",
            "mcp-diagnostics-folia",
            "mcp-diagnostics-spigot",
            "mcp-diagnostics-paper-java21",
            "mcp-diagnostics-bungee",
            "mcp-diagnostics-velocity",
        ),
        NETWORK_FORENSICS_BUNGEE("network-forensics-bungee"),
        SERVEROPS_REALTIME("serverops-realtime"),
        FOLIA_OBSERVED_REGIONS("folia-observed-regions"),
        TERRAIN_PREPARATION("terrain-paper", "terrain-folia"),
        MCP_DIAGNOSTICS_PAPER("mcp-diagnostics-paper"),
        MATRIX_SMOKE("matrix-smoke"),
        ;

        companion object {
            fun from(id: String?): E2eScenario = entries.firstOrNull { id != null && id in it.ids }
                ?: entries.firstOrNull { it == MATRIX_SMOKE && id != null && id.startsWith("matrix-") }
                ?: error("未知 E2E 场景:$id")
        }
    }

    /** 1.12 起才有 ServerLoadEvent；旧版本主类不得在签名中引用它，故桥接为按场景注册的嵌套监听器。 */
    private class ServerLoadBridge(private val owner: ServerProbeE2eHarnessPlugin) : Listener {
        @EventHandler
        fun onServerLoad(event: ServerLoadEvent) {
            owner.handleServerLoad(event.type == ServerLoadEvent.LoadType.STARTUP)
        }
    }

    /** Folia 专属调度任务匣：io.papermc 类型只出现在此嵌套类，旧版本反射主类时不会解析到缺失类型。 */
    private class FoliaTaskBox {
        var target: ScheduledTask? = null
        var control: ScheduledTask? = null

        fun stop(loadEnabled: AtomicBoolean) {
            loadEnabled.set(false)
            target?.cancel()
            control?.cancel()
            target = null
            control = null
        }
    }

    private companion object {
        private const val SCENARIO_ENV = "MC_TESTKIT_E2E_SCENARIO"
        private const val RESULT_FILE_ENV = "MC_TESTKIT_E2E_RESULT_FILE"
        private const val SERVER_PROBE_PLUGIN = "ServerProbe"
        /** 门面就绪等待上限：探针 @PostConstruct 装配很快，但 E2E 环境可能排到较后。 */
        private const val FACADE_AWAIT_MS = 15_000L
        // 仅事件通路仍需要：的 eventSink 落地后，两个常量与方法 emitBusinessEventViaCore 一并删除。
        private const val CONTAINER_CLASS = "top.wcpe.mc.plugin.serverprobe.ioc.bean.BeanContainer"
        private const val BRIDGE_CLIENT_CLASS = "top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeClient"
        private const val E2E_DOMAIN = "e2e"
        /** 旧契约域的域名：用于真机验证向后兼容（必须以 `specDeclared=false` 出现在 manifest 里）。 */
        private const val LEGACY_DOMAIN = "e2e-legacy"
        private const val ACTION_EMIT = "emit"
        private const val ACTION_FAIL = "fail"
        private const val ACTION_SLOW = "slow"
        /** 分片场景的大回执动作：返回约 1 MiB 的确定性载荷。 */
        private const val ACTION_BIG = "big"
        /** 主题订阅场景的动作：一次性发出命中/未命中/未声明三条可靠事件。 */
        private const val ACTION_EMIT_TOPIC = TopicFixturePayload.ACTION_EMIT_TOPIC
        private val E2E_ACTIONS = listOf("echo", ACTION_EMIT, ACTION_FAIL, ACTION_SLOW, ACTION_BIG, ACTION_EMIT_TOPIC)
        /** 三个健康域的能力清单：动作只有 `echo`，本场景从不下发业务命令。 */
        private val HEALTH_ACTIONS = listOf(HealthFixturePayload.ACTION_ECHO)
        private const val EVENT_DEDUP_KEY = "fixture-event"
        private const val PROVIDER_DELAY_MS = 6_000L
        private const val CHECK_DELAY_TICKS = 20L
        /** FR-26 历史回读线程名:该 API 明示可能读盘、宜异步,主线程调用不进 E2E。 */
        private const val HISTORY_THREAD_NAME = "serverprobe-e2e-history"

        /** FR-26 历史回读条数上限:只验契约与"确实来自落盘",不追求全量。 */
        private const val HISTORY_READ_LIMIT = 5

        private const val READ_API_ATTEMPTS = 20
        private const val MATRIX_READ_API_ATTEMPTS = 90
        private const val STORAGE_ATTEMPTS = 20
        private const val FOLIA_PLAYER_ATTEMPTS = 30
        private const val FOLIA_OBSERVE_ATTEMPTS = 40
        /**
         * 分片场景配置里的 `bridge.chunk.max-frame-bytes`。
         *
         * 必须与 `e2e/templates/configs/chunk-fixture/plugins/ServerProbe/config.yml` 一致：
         * fixture 用它逐片核对"每片整帧字节不超过阈值"，两处失配会让断言失去意义。
         */
        private const val CHUNK_MAX_FRAME_BYTES = 65_536
        /** 桥 fixture 证据等待上限（沿用既有 25s 口径）。 */
        private const val BRIDGE_FIXTURE_TIMEOUT_SECONDS = 25L
        /** 分片 fixture 需要传输约 1.4 MiB base64，给足观察窗口（失败时才等这么久）。 */
        private const val CHUNK_FIXTURE_TIMEOUT_SECONDS = 60L
        /** 主题订阅 fixture 含 3s 静默窗口，失败路径也给足余量。 */
        private const val TOPIC_FIXTURE_TIMEOUT_SECONDS = 60L
        /**
         * 健康状态 fixture 的证据等待上限。
         *
         * 含 300ms 超时判定 + 逐次查询的往返，正常路径 2s 内完成；给足余量只为让失败路径
         * 仍能拿到"哪条断言先破"的完整消息，而不是提前超时。
         */
        private const val HEALTH_FIXTURE_TIMEOUT_SECONDS = 60L
        /**
         * 配置重载 fixture 的证据等待上限。
         *
         * 五条命令都是"监听器立刻返回"的形态，正常路径 1s 内完成；
         * 给足余量只为让失败路径仍能拿到"哪条断言先破"的完整消息，而不是提前超时。
         */
        private const val RELOAD_FIXTURE_TIMEOUT_SECONDS = 60L

        /** 托管模式场景：等配置应用 + 一次指标/状态推送 + 零监听判定（故意比其它场景宽）。 */
        private const val MANAGED_FIXTURE_TIMEOUT_SECONDS = 120L

        /** 旧版服务端（无 ServerLoadEvent）的兜底启动延时（ticks）：按 20 tps 约 20 秒，覆盖 1.8 冷启动。 */
        private const val FALLBACK_START_TICKS = 400L
        /** 断言成立时 fixture 写入的值；此处按同一口径判定该条断言通过。 */
        private const val ASSERT_PASSED_VALUE = "true"
        private const val REQUIRED_FOLIA_PLAYERS = 2
        private const val FOLIA_CHUNK_LOAD_TICKS = 40L
        private const val FOLIA_SETTLE_TICKS = 100L

        /**
         * 采基线前的静置时长：必须让 bot 登录、传送、区块生成那阵的噪声离开 Folia 的 1 分钟 TickReport。
         * 1200 ticks ≈ 60s，确保基线至少覆盖一个完整窗口，避免启动历史伪造 target-control 差额。
         */
        private const val FOLIA_BASELINE_SETTLE_TICKS = 1_200L

        /**
         * 负载持续时间：至少覆盖一个完整的 1 分钟 TickReport 窗口，才能与基线比较差额是否真正扩大。
         */
        private const val FOLIA_LOAD_SETTLE_TICKS = 1_200L
        private const val FOLIA_EXPIRE_SETTLE_TICKS = 60L
        private const val FOLIA_TARGET_BLOCK = 0
        private const val FOLIA_TELEPORT_Y = 100
        private const val FOLIA_EXPIRE_ATTEMPTS = 20
        private const val FOLIA_LOAD_OBSERVE_ATTEMPTS = 30
        private const val MIN_FOLIA_LOAD_RUNS = 40
        private const val MIN_TARGET_MSPT_DELTA = 6.0
        private const val MAX_CONTROL_MSPT_DRIFT = 6.0
        private const val FOLIA_LOAD_BUDGET_NANOS = 15_000_000L
        private const val LOAD_MULTIPLIER = 1_103_515_245L
        private const val LOAD_INCREMENT = 12_345L
        private const val CHUNK_COORDINATE_BITS = 4
        private const val FIRST_REGION_TASK_DELAY_TICKS = 1L
        private const val REGION_TASK_PERIOD_TICKS = 1L
        private const val UNKNOWN_REGION_ID = -1L
        private const val UNKNOWN_CHUNK_COORDINATE = Int.MIN_VALUE
        private const val MAX_MCP_ERROR_RESPONSE_CHARS = 512
        /**
         * 提交给 `arthas_execute` 的任务超时：15s（原 5000）。
         *
         * 这是**任务自身**的超时，与上面的轮询窗口是两回事：轮询再久，任务在 5s 就先 `TIMED_OUT` 了。
         * 冷启动时 Arthas 加载运行时闭包本身就要几秒，`sc` 再快也容易被 5s 卡掉；两个值必须一起放宽，
         * 否则只改轮询等于没改。
         */
        private const val ARTHAS_TASK_TIMEOUT_MILLIS = 15_000

        /**
         * Arthas 任务状态的轮询窗口：150 × 100ms ≈ 15s。
         *
         * 原为 50 × 100ms ≈ 5s。冷启动时 Arthas 要先加载运行时闭包再执行 `sc`，5s 在负载高的
         * runner 上余量偏窄——超了就会被判成 `Arthas sc 未在限定时间完成`，属于环境抖动导致的假红。
         * 这里放宽到 15s：轮询在拿到 SUCCEEDED 时立即返回，正常路径不会因此变慢。
         */
        private const val ARTHAS_STATUS_ATTEMPTS = 150
        private const val ARTHAS_STATUS_INTERVAL_MILLIS = 100L

        /**
         * `watch -n 1` 的触发窗口：50 × 100ms ≈ 5s。
         *
         * 原为 10 × 100ms ≈ 1s。这段循环会反复调用一次目标方法并查状态，1s 内若 watch 增强
         * 尚未挂稳，就会空转到窗口结束（随后由 awaitArthasSuccess 兜底），把压力转嫁给下游等待。
         * 同样在成功时立即返回，不拖慢正常路径。
         */
        private const val WATCH_TRIGGER_ATTEMPTS = 50
        private const val WATCH_TRIGGER_INTERVAL_MILLIS = 100L
        private const val WATCH_TARGET_VALUE = "mcp-watch-once"
        private const val OVERWORLD_DIMENSION = "minecraft:overworld"
        private const val NETHER_DIMENSION = "minecraft:the_nether"
        private const val SERVEROPS_HARNESS_PLUGIN = "ServerProbeE2eHarness"
        private const val SERVEROPS_BOT_ONE = "ServerOpsProbe1"
        private const val SERVEROPS_BOT_TWO = "ServerOpsProbe2"
        private const val SERVEROPS_PROVIDER_SETTLE_MS = 1_500L
        private const val SERVEROPS_PLAYER_WAIT_MS = 30_000L
        private const val SERVEROPS_ACTION_WAIT_MS = 10_000L
        private const val SERVEROPS_TEMP_BAN_DURATION_MS = 600_000L
        private const val SERVEROPS_POLL_MS = 200L
        private const val SERVEROPS_EVIDENCE_CHARS = 360
    }
}
