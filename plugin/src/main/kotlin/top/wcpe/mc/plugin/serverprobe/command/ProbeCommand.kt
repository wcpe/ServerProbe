package top.wcpe.mc.plugin.serverprobe.command

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandBody
import taboolib.common.platform.command.CommandHeader
import taboolib.common.platform.command.mainCommand
import taboolib.common.platform.command.subCommand
import taboolib.common.platform.function.getDataFolder
import taboolib.module.lang.asLangText
import taboolib.module.lang.sendLang
import top.wcpe.mc.plugin.serverprobe.api.ProbeReadApi
import top.wcpe.mc.plugin.serverprobe.api.enums.TickSampleSource
import top.wcpe.mc.plugin.serverprobe.api.model.diagnostics.HttpCall
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.JvmMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.MetricSnapshot
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ObservedRegionWorldMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.player.PingBucket
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ProxyMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.ServerMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.startup.StartupItemTiming
import top.wcpe.mc.plugin.serverprobe.api.model.startup.StartupProfile
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.TickSample
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.WorldMetrics
import top.wcpe.mc.plugin.serverprobe.core.agent.HttpCallStore
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.cpu.CpuAttributionSampler
import top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasRuntime
import top.wcpe.mc.plugin.serverprobe.core.mcp.McpControlPlane
import top.wcpe.mc.plugin.serverprobe.core.startup.SlowPluginRanking
import top.wcpe.taboolib.ioc.annotation.Inject
import java.io.File

/**
 * `/probe`运维探针命令(M1 用户可见核心)。
 *
 * 提供六个只读子命令(health/startup/tps/gc/world/proxy),把探针采集到的指标与启动画像
 * 以中文/英文(i18n)文本呈现给运维。所有用户可见文案均经 [sendLang]/[asLangText] 走语言文件,
 * 逻辑层不散落硬编码文案(规范第 6 条);数值格式化统一委托 [ProbeFormat]。
 *
 * **取值来源**:经 [ProbeReadApi](只读开放接口)读取内存中的最新快照 / 近期历史 / 最近启动画像。
 * 命令层仅做"取值 + 格式化 + 发送",**无业务逻辑、无阻塞 IO**——[ProbeReadApi] 读的是内存快照,轻量;
 * 故不另起异步任务(规范:命令禁止主线程阻塞,此处不阻塞,见 Card 03)。
 *
 * **依赖获取方式(容器内取用的依据)**:本类是 Kotlin `object`,**不**标注 `@Service`
 * (Kotlin `object`构造私有,不可作为受管 bean——与主类 `ServerProbe`同理)。
 * 其 [readApi] 字段标注 `top.wcpe.taboolib.ioc`的 [Inject]:IOC 的 `ObjectInjector`会在 `ENABLE`
 * 阶段扫描 jar 内所有含 `@Inject`字段的 `object`,按类型从容器解析并注入到 `object`的 `INSTANCE`单例;
 * 而 TabooLib 命令扫描器(`SimpleCommandRegister`)注册命令时取的恰是同一 `INSTANCE`
 * (`ClassVisitor.findInstance`对 `object`返回其单例),故运行期执行子命令时 [readApi] 已注入就绪。
 * 接口 [ProbeReadApi] 经 `BeanResolver`按类型解析到 `@Service`实现 `ProbeReadApiImpl`。
 *
 * **权限**:主命令 `serverprobe.command`;各子命令 `serverprobe.command.<sub>`。
 * `permissionMessage`为纯文本(高版本 Paper 的 Adventure 链路下避免 legacy 色码告警)。
 *
 * **进度说明**:proxy 子命令已于 P9 接入代理端真实数据(总在线 + 各子服在线);
 * world 子命令已于 M2 接入世界/实体采集(各世界区块/实体/方块实体数,见其子命令 KDoc)。
 */
@CommandHeader(
    name = "probe",
    permission = "serverprobe.command",
    permissionMessage = "你没有权限使用该命令"
)
object ProbeCommand {

    /**
     * 只读开放接口,由 IOC `ObjectInjector`在 `ENABLE`阶段按类型注入(见类 KDoc)。
     *
     * 声明为 `lateinit`:注入发生在容器初始化之后、命令实际执行之前,执行期访问安全。
     */
    @Inject
    lateinit var readApi: ProbeReadApi

    /**
     * 外呼近期缓冲(core),由 IOC 注入;供 `/probe http`回看最近的对外网络调用(M5)。
     */
    @Inject
    lateinit var httpCallStore: HttpCallStore

    /**
     * 运行期 CPU 归因采样器(core),由 IOC 注入;供 `/probe cpu`查看各插件样本占比。
     */
    @Inject
    lateinit var cpuSampler: CpuAttributionSampler

    /**
     * MCP 控制面(core),由 IOC 注入;供 `/probe mcp on|off`运行期起停端点。
     */
    @Inject
    lateinit var mcpControlPlane: McpControlPlane

    /**
     * Arthas 运行期启停契约(core),由 IOC 注入;供 `/probe mcp arthas on|off`加载/卸载运行时。
     *
     * 注入的是 [top.wcpe.mc.plugin.serverprobe.core.mcp.ArthasRuntimeRegistry] 注册表(该接口下唯一的
     * IOC Bean);诊断模块在启动期把启停实现注册进来,未装配诊断模块时降级为安全失败(不抛异常),
     * 命令在任意平台均可执行。
     */
    @Inject
    lateinit var arthasRuntime: ArthasRuntime

    /**
     * 告警历史通道(core),由 IOC 注入;供 `/probe alerts` 回查最近告警事件(FR-29)。
     *
     * 通道随告警引擎装配自注册;引擎未开启时该 Bean 仍存在但无历史文件,查询返回空列表。
     */
    @Inject
    lateinit var alertHistory: top.wcpe.mc.plugin.serverprobe.core.alert.channel.AlertHistoryChannel

    /**
     * 数据包取证服务(core),由 IOC 注入;供 `/probe forensics on|off|status` 运行期临时开关。
     *
     * 逐包取证默认关闭(事故现场临时取证用途),故必须能在运行期按需开启、抓够样本后关闭。
     */
    @Inject
    lateinit var forensicsService: top.wcpe.mc.plugin.serverprobe.core.forensics.PacketForensicsService

    /**
     * 主命令 / 帮助:列出全部子命令(全程 i18n)。
     *
     * 不使用 `createHelper()`(其 `§cUsage:`前缀为内置英文,无法走语言文件),改为逐行 [sendLang]
     * 输出本地化帮助,保证中英一致呈现。
     */
    @CommandBody
    val main = mainCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            sender.sendLang("command-help-header")
            sender.sendLang("command-help-health")
            sender.sendLang("command-help-startup")
            sender.sendLang("command-help-tps")
            sender.sendLang("command-help-gc")
            sender.sendLang("command-help-world")
            sender.sendLang("command-help-ping")
            sender.sendLang("command-help-proxy")
            sender.sendLang("command-help-cpu-sample")
            sender.sendLang("command-help-debug")
            sender.sendLang("command-help-reload")
            sender.sendLang("command-help-flamegraph")
            sender.sendLang("command-help-http")
            sender.sendLang("command-help-mcp")
            sender.sendLang("command-help-forensics")
        }
    }

    /**
     * `/probe health`:总体概览(TPS/MSPT/堆已用·最大/在线人数/运行时长)。
     *
     * 取 [ProbeReadApi.latestSnapshot];尚无采样时提示"采集中"。服务器维度字段(TPS/在线/运行时长)
     * 在代理端快照为 null,以 N/A / 占位呈现。
     */
    @CommandBody(permission = "serverprobe.command.health")
    val health = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val snapshot = readApi.latestSnapshot()
            if (snapshot == null) {
                sender.sendLang("command-no-data")
                return@execute
            }
            sendHealth(sender, snapshot)
        }
    }

    /**
     * `/probe startup`:最近一次启动画像(验收核心)。
     *
     * 取 [ProbeReadApi.lastStartupProfile]:输出端到端总时长、慢插件 Top-N(条数取 [ProbeConfig.startupTopN])、
     * 各世界耗时;无画像时提示"尚无启动画像"。
     *
     * 注:与"上次启动"的 Δ 对比由启动监听器在就绪时算出并存入内存,经 [ProbeReadApi.lastStartupComparisonSummary]
     * 在命令末尾呈现;首次启动(无上一份)时给出"无基线"提示。
     */
    @CommandBody(permission = "serverprobe.command.startup")
    val startup = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val profile = readApi.lastStartupProfile()
            if (profile == null) {
                sender.sendLang("command-startup-none")
                return@execute
            }
            sendStartup(sender, profile)
        }
    }

    /**
     * `/probe tps`:TPS(1/5/15 分钟)与 MSPT(avg/p95/p99)。Folia 上全局值取自 global region 的
     * tick 健康度（`RegionizedServer.getGlobalTickData()` 口径，source=`FOLIA_GLOBAL_REGION`），并额外输出
     * 已观测 region 的世界汇总和明细，避免将局部真实 tick 伪装成全局指标。
     *
     * 取 `latestSnapshot()?.server?.tick`:字段为 null(global tick 句柄读取失败熔断或采样器不可用)时显示 N/A;
     * server 为 null(代理端语义)时提示该端无此指标。
     */
    @CommandBody(permission = "serverprobe.command.tps")
    val tps = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val snapshot = readApi.latestSnapshot()
            if (snapshot == null) {
                sender.sendLang("command-no-data")
                return@execute
            }
            val server = snapshot.server
            if (server == null) {
                sender.sendLang("command-server-only")
                return@execute
            }
            sendTps(sender, server)
            // 聚合补充行:对近 N 份快照做跨快照统计,窗口大小取配置
            sendTpsAggregation(sender)
        }
    }

    /**
     * `/probe gc`:GC(young/old 的 count/timeMs)与堆/非堆/关键内存池。
     *
     * 取 `latestSnapshot()?.jvm`;尚无采样时提示"采集中"。JVM 指标全平台通用,代理端同样可用。
     */
    @CommandBody(permission = "serverprobe.command.gc")
    val gc = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val snapshot = readApi.latestSnapshot()
            if (snapshot == null) {
                sender.sendLang("command-no-data")
                return@execute
            }
            sendGc(sender, snapshot.jvm)
        }
    }

    /**
     * `/probe world`:各世界指标(已加载区块数、实体数、方块实体数;)。
     *
     * 取 `latestSnapshot()?.server?.worlds`:server 为 null(代理端语义)时提示该端无此指标;
     * worlds 为 null/空(世界采样尚未产出,采样周期独立于主采集)时提示"采集中"。
     * Folia 受限项(实体/方块实体数为 -1)以 N/A 文案兜底。
     */
    @CommandBody(permission = "serverprobe.command.world")
    val world = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val snapshot = readApi.latestSnapshot()
            if (snapshot == null) {
                sender.sendLang("command-no-data")
                return@execute
            }
            val server = snapshot.server
            if (server == null) {
                sender.sendLang("command-server-only")
                return@execute
            }
            sendWorld(sender, server)
        }
    }

    /**
     * `/probe ping`:在线玩家 ping 分布。
     *
     * 取 `latestSnapshot()?.server?.pingDistribution`:服务端各 ping 区间桶人数;
     * server 为 null(代理端)提示该端无此指标;分布为 null(无人或版本不支持)提示暂无数据。
     */
    @CommandBody(permission = "serverprobe.command.ping")
    val ping = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val snapshot = readApi.latestSnapshot()
            if (snapshot == null) {
                sender.sendLang("command-no-data")
                return@execute
            }
            val server = snapshot.server
            if (server == null) {
                sender.sendLang("command-server-only")
                return@execute
            }
            sendPing(sender, server.pingDistribution)
        }
    }

    /**
     * `/probe cpu`:运行期各插件 CPU 采样归因 Top-N。
     *
     * 取 [CpuAttributionSampler.snapshot](窗口内各插件样本计数 + 占比)。
     * 只读最近窗口或手动采样结果，只有 sample 子命令才会触发一次后台抓栈。
     */
    @CommandBody(permission = "serverprobe.command.cpu")
    val cpu = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val metrics = cpuSampler.snapshot(ProbeConfig.startupTopN())
            if (metrics.isEmpty()) {
                sender.sendLang(if (cpuSampler.isSampling()) "command-cpu-empty" else "command-cpu-idle")
                return@execute
            }
            sender.sendLang("command-cpu-title")
            metrics.forEach { m ->
                sender.sendLang("command-cpu-line", m.plugin, m.sampleCount, ProbeFormat.percentOrNull(m.percent / 100.0) ?: "0%")
            }
        }
        literal("sample") {
            execute<ProxyCommandSender> { sender, _, _ -> RuntimeConfigCommand.run(sender, "sample", cpuSampler) }
        }
    }

    @CommandBody(permission = "serverprobe.command.debug")
    val debug = subCommand {
        execute<ProxyCommandSender> { sender, _, _ -> RuntimeConfigCommand.run(sender, "status", cpuSampler) }
        listOf("on", "off", "status", "deadlocks").forEach { action ->
            literal(action) {
                execute<ProxyCommandSender> { sender, _, _ -> RuntimeConfigCommand.run(sender, action, cpuSampler) }
            }
        }
    }

    @CommandBody(permission = "serverprobe.command.reload")
    val reload = subCommand {
        execute<ProxyCommandSender> { sender, _, _ -> RuntimeConfigCommand.run(sender, "reload", cpuSampler) }
    }

    /**
     * `/probe proxy`:代理端总在线、各子服在线与 ping、玩家路由、每玩家 ping。
     *
     * 取 `latestSnapshot()?.proxy`:在代理端(BungeeCord)呈现总在线 + 各子服 `name: online [ping]` +
     * 每玩家 ping Top-N + 玩家路由;在服务端 `proxy`为 null,提示"此为服务端,代理端请在
     * BungeeCord 执行 /probe proxy";尚无采样时提示"采集中"。
     */
    @CommandBody(permission = "serverprobe.command.proxy")
    val proxy = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val snapshot = readApi.latestSnapshot()
            if (snapshot == null) {
                sender.sendLang("command-no-data")
                return@execute
            }
            val proxy = snapshot.proxy
            if (proxy == null) {
                sender.sendLang("command-proxy-server-side")
                return@execute
            }
            sendProxy(sender, proxy)
        }
    }

    /**
     * `/probe flamegraph`:生成启动火焰图 & 瀑布图 HTML(M5)。
     *
     * 从 [ProbeReadApi.lastStartupProfile] 读取最近启动画像,
     * 经 [FlamegraphExporter] 生成自包含 HTML(火焰图 + 时间线),
     * 输出到 `data/flamegraph/`目录。需挂载启动 agent 方有热点/时间线数据。
     */
    @CommandBody(permission = "serverprobe.command.flamegraph")
    val flamegraph = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val profile = readApi.lastStartupProfile()
            if (profile == null) {
                sender.sendLang("command-startup-none")
                return@execute
            }
            if (!profile.agentAttached) {
                sender.sendLang("command-flamegraph-agent-absent")
                return@execute
            }
            val dataDir = File(getDataFolder(), "flamegraph")
            val file = FlamegraphExporter.export(profile, dataDir)
            sender.sendLang("command-flamegraph-exported", file.absolutePath)
        }
    }

    /**
     * `/probe http`:回看最近的对外网络外呼(M5)。
     *
     * 取 [HttpCallStore] 近期缓冲(由外呼监控服务在运行期实时填充),倒序展示插件/方法/URL/响应码/耗时/触发处。
     * 缓冲为空时:若启动 agent 未挂载则提示启用方式,否则提示暂无外呼。
     */
    @CommandBody(permission = "serverprobe.command.http")
    val http = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val recent = httpCallStore.recent(HTTP_DISPLAY_LIMIT)
            if (recent.isEmpty()) {
                val attached = readApi.lastStartupProfile()?.agentAttached == true
                sender.sendLang(if (attached) "command-http-empty" else "command-http-agent-absent")
                return@execute
            }
            sendHttp(sender, recent)
        }
    }

    /**
     * `/probe alerts`:回查最近的告警事件。
     *
     * 取值与渲染独立在 [AlertsCommandHandler](理由同 [McpCommandHandler]):命令层只做分发。
     */
    @CommandBody(permission = "serverprobe.command.alerts")
    val alerts = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            AlertsCommandHandler.render(sender, alertHistory)
        }
    }

    /**
     * `/probe mcp ...`:运行期开关 MCP 诊断控制面(见 ADR-0028)。
     *
     * 两级开关:端点级([mcpControlPlane])只起 HTTP 端点,原生工具立即可用;Arthas 级([arthasRuntime])才
     * 付出解包与 Instrumentation 附加代价。参数用 `dynamic`收单串后在代码内分发(项目无三级 `literal`先例)。
     *
     * **仅控制台/RCON**:开启 MCP 等于授予 JVM 完整控制权,游戏内玩家即便持有权限也拒绝,防"游戏内管理员提权";
     * 判定用**控制台类型白名单**(见 [McpCommandHandler.isConsoleSender]),命令方块等非玩家发送者不再被放行——
     * 旧实现"非玩家即放行"在 1.16.5 上把命令方块也放进来[ProxyCommandSender.isOp]恒真,等于把控制权交给红石。
     */
    @CommandBody(permission = "serverprobe.command.mcp")
    val mcp = subCommand {
        dynamic("on|off|status|arthas on|arthas off") {
            suggestion<ProxyCommandSender>(uncheck = true) { _, _ -> MCP_ACTIONS }
            // 参数白名单在 execute 内统一校验：dynamic 的 restrict 无法表达"两段式"取值（arthas on/off）。
            execute<ProxyCommandSender> { sender, context, _ ->
                if (!McpCommandHandler.isConsoleSender(sender)) {
                    sender.sendLang("command-mcp-console-only")
                    return@execute
                }
                when (context.get("on|off|status|arthas on|arthas off").trim().lowercase()) {
                    "on" -> McpCommandHandler.on(sender, mcpControlPlane)
                    "off" -> McpCommandHandler.off(sender, mcpControlPlane, arthasRuntime)
                    "status" -> McpCommandHandler.status(sender, mcpControlPlane, arthasRuntime)
                    ARTHAS_ON -> McpCommandHandler.arthasOn(sender, arthasRuntime)
                    ARTHAS_OFF -> McpCommandHandler.arthasOff(sender, arthasRuntime)
                    else -> sender.sendLang("command-mcp-usage")
                }
            }
        }
    }

    /**
     * 数据包取证运行期开关。
     *
     * 默认关闭(`network-forensics.enabled: false`)：逐包记录会持续写入本地 SQLite，在机械盘上
     * 是满负荷随机写。它真正的用法是**事故现场临时取证**——怀疑刷包/攻击时 `on`，抓够样本后 `off`。
     *
     * **仅控制台/RCON**：开启后会把玩家 IP、UUID 与包类型落库，属敏感诊断能力，与 `/probe mcp`
     * 同口径拒绝游戏内玩家自行开启。
     */
    @CommandBody(permission = "serverprobe.command.forensics")
    val forensics = subCommand {
        dynamic("on|off|status") {
            suggestion<ProxyCommandSender>(uncheck = true) { _, _ -> FORENSICS_ACTIONS }
            execute<ProxyCommandSender> { sender, context, _ ->
                if (!McpCommandHandler.isConsoleSender(sender)) {
                    sender.sendLang("command-forensics-console-only")
                    return@execute
                }
                when (context.get("on|off|status").trim().lowercase()) {
                    "on" -> ForensicsCommandHandler.on(sender, forensicsService)
                    "off" -> ForensicsCommandHandler.off(sender, forensicsService)
                    "status" -> ForensicsCommandHandler.status(sender, forensicsService)
                    else -> sender.sendLang("command-forensics-usage")
                }
            }
        }
    }

    /**
     * 渲染 health 概览。
     *
     * server 维度(TPS/在线/运行时长)在代理端为 null,统一以 N/A 文案兜底,保证一条命令在任意端都有可读输出。
     *
     * @param sender 命令发送者。
     * @param snapshot 最新指标快照。
     */
    private fun sendHealth(sender: ProxyCommandSender, snapshot: MetricSnapshot) {
        val na = sender.asLangText("command-na")
        val server = snapshot.server
        val tps1m = server?.let { ProbeFormat.tpsOrNull(it.tick.tps1m) } ?: na
        val msptAvg = server?.let { ProbeFormat.msptOrNull(it.tick.msptAvg) } ?: na
        val players = server?.let { "${it.onlinePlayers}/${it.maxPlayers}" } ?: na
        val uptime = server?.let { ProbeFormat.duration(it.uptimeMs) } ?: na
        sender.sendLang("command-health-title")
        sender.sendLang("command-health-tps", tps1m, msptAvg)
        sender.sendLang(
            "command-health-heap",
            ProbeFormat.bytes(snapshot.jvm.heapUsedBytes),
            heapMaxText(sender, snapshot.jvm.heapMaxBytes)
        )
        // CPU 占用率:processCpuLoad/systemCpuLoad 为 -1.0(JDK 不提供)时 percentOrNull 返回 null,以 N/A 兜底
        sender.sendLang(
            "command-health-cpu",
            ProbeFormat.percentOrNull(snapshot.jvm.processCpuLoad) ?: na,
            ProbeFormat.percentOrNull(snapshot.jvm.systemCpuLoad) ?: na
        )
        sender.sendLang("command-health-players", players)
        sender.sendLang("command-health-uptime", uptime)
    }

    /**
     * 渲染 startup 启动画像。
     *
     * 基础段(总时长 / 慢插件 / 世界耗时 / 对比)对全部画像呈现;**agent 增强段**(A3)按
     * [StartupProfile.agentAttached] 分支:挂载时追加库下载 Top-N、主线程热点 Top-N 与 agent 精确逐插件
     * load/enable Top-N;未挂载时给出一行启用提示([sendAgentSection])。
     *
     * @param sender 命令发送者。
     * @param profile 最近一次启动画像。
     */
    private fun sendStartup(sender: ProxyCommandSender, profile: StartupProfile) {
        sender.sendLang("command-startup-title")
        sender.sendLang("command-startup-total", ProbeFormat.seconds(profile.totalMs))

        val topN = ProbeConfig.startupTopN()
        // 慢插件榜口径与 /metrics 共用 SlowPluginRanking(择优 Incision > agent > 日志解析,并同样截断 Top-N):
        // 两处出口同源同截,避免同一实例上面板与命令给出不同数字(真机验收发现的 FR-25 不一致)。
        val slowPlugins = SlowPluginRanking.top(profile, topN)
        sender.sendLang("command-startup-plugins-title", topN)
        if (slowPlugins.isEmpty()) {
            sender.sendLang("command-startup-plugins-empty")
        } else {
            slowPlugins.forEach { timing ->
                sender.sendLang("command-startup-plugin-line", timing.name, ProbeFormat.seconds(timing.enableMs))
            }
        }

        sender.sendLang("command-startup-worlds-title")
        if (profile.worldTimings.isEmpty()) {
            sender.sendLang("command-startup-worlds-empty")
        } else {
            profile.worldTimings.forEach { timing ->
                sender.sendLang("command-startup-world-line", timing.name, ProbeFormat.seconds(timing.loadMs))
            }
        }

        // agent 增强段(A3):挂载时展示库下载 / 主线程热点 / agent 精确逐插件耗时;未挂载时一行启用提示
        sendAgentSection(sender, profile, topN)

        // 与上次启动的 Δ 对比:启动时已由监听器算出并存入内存,此处直接取用;无上一份(首次启动)时给出提示。
        // 注:对比摘要内容由 StartupComparator 生成,目前为中文;M1 作为 {0} 原样填入,其内容 i18n 留 M2。
        val comparison = readApi.lastStartupComparisonSummary()
        if (comparison != null) {
            sender.sendLang("command-startup-compare", comparison)
        } else {
            sender.sendLang("command-startup-compare-none")
        }
    }

    /**
     * 渲染 startup 的 agent 增强段(A3)。
     *
     * **未挂载**([StartupProfile.agentAttached] 为 false):仅输出一行提示,引导运维在启动命令加
     * `-javaagent:plugins/ServerProbe.jar`以获取库下载 / 主线程热点等更早期数据。
     *
     * **已挂载**:依次输出——
     * - 库下载 Top-N(按耗时降序;来自 [StartupProfile.libraryTimings]);
     * - 主线程热点 Top-N(按命中降序;来自 [StartupProfile.mainThreadHotspots]);
     * - 配置加载 / 事件注册 / 命令注册 Top-N(均为"命名项耗时",分别来自 [StartupProfile.configTimings] /
     *   [StartupProfile.eventTimings] / [StartupProfile.commandTimings])。
     *
     * 注:agent 精确逐插件 enable 耗时已在 [sendStartup] 的主"慢插件榜"中择优呈现(挂载时主榜即用之),
     * 故此处不再单列,避免两份榜并列打架。各列表为 null/空时以对应"空"文案兜底。
     *
     * @param sender 命令发送者。
     * @param profile 最近一次启动画像。
     * @param topN 展示条数(取 [ProbeConfig.startupTopN])。
     */
    private fun sendAgentSection(sender: ProxyCommandSender, profile: StartupProfile, topN: Int) {
        if (!profile.agentAttached) {
            sender.sendLang("command-startup-agent-absent")
            return
        }

        sender.sendLang("command-startup-libs-title", topN)
        val libraries = profile.libraryTimings.orEmpty().sortedByDescending { it.loadMs }.take(topN)
        if (libraries.isEmpty()) {
            sender.sendLang("command-startup-libs-empty")
        } else {
            libraries.forEach { timing ->
                sender.sendLang("command-startup-lib-line", timing.name, ProbeFormat.seconds(timing.loadMs))
            }
        }

        sender.sendLang("command-startup-hotspots-title", topN)
        val hotspots = profile.mainThreadHotspots.orEmpty().take(topN)
        if (hotspots.isEmpty()) {
            sender.sendLang("command-startup-hotspots-empty")
        } else {
            hotspots.forEach { hotspot ->
                sender.sendLang("command-startup-hotspot-line", hotspot.frame, hotspot.sampleCount)
            }
        }

        // config/event/command 三类聚合(agent 独有,与库下载同款"命名项耗时"形态),复用通用渲染
        sendItemSection(sender, "command-startup-configs-title", profile.configTimings, topN)
        sendItemSection(sender, "command-startup-events-title", profile.eventTimings, topN)
        sendItemSection(sender, "command-startup-commands-title", profile.commandTimings, topN)
    }

    /**
     * 渲染一类"命名项耗时"的 Top-N 区段(配置加载/事件注册/命令注册)。
     *
     * 标题经 [titleKey] 本地化(带 {0}=topN);各项用通用行 `command-startup-item-line`({0}=名,{1}=耗时),
     * 为空时输出 `command-startup-item-empty`。三类结构同构,故复用同一渲染消除重复。
     *
     * @param sender 命令发送者。
     * @param titleKey 区段标题的语言键。
     * @param timings 该维度耗时列表(可空)。
     * @param topN 展示条数。
     */
    private fun sendItemSection(
        sender: ProxyCommandSender,
        titleKey: String,
        timings: List<StartupItemTiming>?,
        topN: Int
    ) {
        sender.sendLang(titleKey, topN)
        val items = timings.orEmpty().sortedByDescending { it.costMs }.take(topN)
        if (items.isEmpty()) {
            sender.sendLang("command-startup-item-empty")
        } else {
            items.forEach { timing ->
                sender.sendLang("command-startup-item-line", timing.name, ProbeFormat.seconds(timing.costMs))
            }
        }
    }

    /**
     * 渲染 tps 详情。可空字段为 null 时显示 N/A(global tick 读取熔断或采样器不可用)。
     *
     * @param sender 命令发送者。
     * @param server 服务器指标，包含全局 tick 与 Folia 已观测 region。
     */
    private fun sendTps(sender: ProxyCommandSender, server: ServerMetrics) {
        val tick = server.tick
        val na = sender.asLangText("command-na")
        val source = tick.source ?: TickSampleSource.UNAVAILABLE
        sender.sendLang("command-tps-title")
        sender.sendLang("command-tps-source", source.name)
        if (source == TickSampleSource.FOLIA_GLOBAL_REGION) {
            sender.sendLang("command-tps-source-folia")
        }
        sender.sendLang(
            "command-tps-line",
            ProbeFormat.tpsOrNull(tick.tps1m) ?: na,
            ProbeFormat.tpsOrNull(tick.tps5m) ?: na,
            ProbeFormat.tpsOrNull(tick.tps15m) ?: na
        )
        sender.sendLang(
            "command-mspt-line",
            ProbeFormat.msptOrNull(tick.msptAvg) ?: na,
            ProbeFormat.msptOrNull(tick.msptP95) ?: na,
            ProbeFormat.msptOrNull(tick.msptP99) ?: na
        )
        sendObservedRegions(sender, server)
    }

    /** 渲染 Folia 已观测 region；没有 region 样本时不追加空区段。 */
    private fun sendObservedRegions(sender: ProxyCommandSender, server: ServerMetrics) {
        val worlds = server.observedRegionWorlds.orEmpty()
        val regions = server.observedRegions.orEmpty()
        if (worlds.isEmpty() && regions.isEmpty()) {
            return
        }
        sender.sendLang("command-folia-regions-title")
        worlds.sortedBy { it.worldName }.forEach { sendObservedWorld(sender, it) }
        regions.sortedWith(compareBy({ it.worldName }, { it.regionSequence }))
            .forEach { sendObservedRegion(sender, it) }
    }

    /** 渲染一个世界级已观测 region 汇总。 */
    private fun sendObservedWorld(sender: ProxyCommandSender, world: ObservedRegionWorldMetrics) {
        sender.sendLang(
            "command-folia-region-world-line",
            world.worldName,
            world.activeRegions,
            world.playerCount,
            world.entityCount,
            world.chunkCount,
            world.sampleCount
        )
        sendObservedTicks(
            sender,
            "command-folia-region-world-tick",
            ObservedTickMetrics.from(world)
        )
    }

    /** 渲染一个 region 明细。 */
    private fun sendObservedRegion(sender: ProxyCommandSender, region: ObservedRegionMetrics) {
        sender.sendLang(
            "command-folia-region-line",
            region.worldName,
            region.foliaRegionId,
            region.regionSequence,
            region.centerChunkX,
            region.centerChunkZ,
            region.playerCount,
            region.entityCount,
            region.chunkCount,
            region.sampleCount
        )
        sendObservedTicks(
            sender,
            "command-folia-region-tick",
            ObservedTickMetrics.from(region)
        )
    }

    /** 统一渲染已观测 region 的 TPS/MSPT 三分位，避免世界汇总与明细格式漂移。 */
    private fun sendObservedTicks(
        sender: ProxyCommandSender,
        langKey: String,
        metrics: ObservedTickMetrics
    ) {
        val na = sender.asLangText("command-na")
        sender.sendLang(
            langKey,
            ProbeFormat.tpsOrNull(metrics.tpsAvg) ?: na,
            ProbeFormat.tpsOrNull(metrics.tpsP95) ?: na,
            ProbeFormat.tpsOrNull(metrics.tpsP99) ?: na,
            ProbeFormat.msptOrNull(metrics.msptAvg) ?: na,
            ProbeFormat.msptOrNull(metrics.msptP95) ?: na,
            ProbeFormat.msptOrNull(metrics.msptP99) ?: na
        )
    }

    /** 已观测 region 的 TPS/MSPT 数值载体，避免命令渲染方法拥有过多参数。 */
    private data class ObservedTickMetrics(
        val tpsAvg: Double?,
        val tpsP95: Double?,
        val tpsP99: Double?,
        val msptAvg: Double?,
        val msptP95: Double?,
        val msptP99: Double?
    ) {
        companion object {
            fun from(world: ObservedRegionWorldMetrics): ObservedTickMetrics = ObservedTickMetrics(
                world.tpsAvg,
                world.tpsP95,
                world.tpsP99,
                world.msptAvg,
                world.msptP95,
                world.msptP99
            )

            fun from(region: ObservedRegionMetrics): ObservedTickMetrics = ObservedTickMetrics(
                region.tpsAvg,
                region.tpsP95,
                region.tpsP99,
                region.msptAvg,
                region.msptP95,
                region.msptP99
            )
        }
    }

    /**
     * 渲染 tps 的聚合补充行:对近 N 份快照统计 TPS 均值 / MSPT p95·p99 / GC young·old 速率。
     *
     * 取 [ProbeReadApi.aggregated],窗口大小取 [ProbeConfig.aggregationWindow]。优雅降级:
     * 窗口内无任何快照(`windowSampleCount == 0`,如刚启动)时仅提示"暂无聚合数据";有快照但
     * 单项不可计算(无 TPS 样本、GC 速率差分样本不足等)时该项以 N/A 兜底。
     *
     * @param sender 命令发送者。
     */
    private fun sendTpsAggregation(sender: ProxyCommandSender) {
        val aggregated = readApi.aggregated(ProbeConfig.aggregationWindow())
        sender.sendLang("command-tps-agg-title")
        if (aggregated.windowSampleCount == 0) {
            sender.sendLang("command-tps-agg-empty")
            return
        }
        val na = sender.asLangText("command-na")
        sender.sendLang("command-tps-agg-window", aggregated.windowSampleCount)
        sender.sendLang(
            "command-tps-agg-tps",
            ProbeFormat.tpsOrNull(aggregated.tpsAvg) ?: na,
            ProbeFormat.msptOrNull(aggregated.msptP95) ?: na,
            ProbeFormat.msptOrNull(aggregated.msptP99) ?: na
        )
        sender.sendLang(
            "command-tps-agg-gc",
            gcRateText(aggregated.gcYoungRatePerSec, na),
            gcRateText(aggregated.gcOldRatePerSec, na)
        )
    }

    /**
     * GC 速率文案:可计算时格式化为保留两位小数的"次/秒",不可计算(null,如样本不足/重启回绕)时为 N/A。
     *
     * @param rate GC 次数速率(次/秒);不可计算时为 null。
     * @param na N/A 占位文案(由调用方经 i18n 取得,避免重复取值)。
     * @return 可读的速率文案。
     */
    private fun gcRateText(rate: Double?, na: String): String =
        rate?.let { String.format(java.util.Locale.ROOT, "%.2f", it) } ?: na

    /**
     * 渲染 world 详情:逐世界输出已加载区块数、实体数、方块实体数。
     *
     * worlds 为 null(尚未采样,采样周期独立于主采集)或空时提示"采集中";Folia 受限项(实体/
     * 方块实体数为 -1)以 N/A 文案兜底。
     *
     * @param sender 命令发送者。
     * @param server 服务器指标(其 worlds 字段为世界明细)。
     */
    private fun sendWorld(sender: ProxyCommandSender, server: ServerMetrics) {
        val worlds = server.worlds
        if (worlds.isNullOrEmpty()) {
            sender.sendLang("command-no-data")
            return
        }
        sender.sendLang("command-world-title")
        worlds.forEach { world ->
            sender.sendLang(
                "command-world-line",
                world.name,
                world.loadedChunks,
                worldCountText(sender, world.entityCount),
                worldCountText(sender, world.tileEntityCount)
            )
        }
    }

    /**
     * 世界计数文案:-1(Folia 受限,N/A)时显示 N/A 文案,否则为原始数值字符串。
     *
     * @param sender 命令发送者(用于取 i18n 文案)。
     * @param count 计数值;-1 表示该项不可用(N/A)。
     * @return 可读的计数文案。
     */
    private fun worldCountText(sender: ProxyCommandSender, count: Int): String =
        if (count < 0) sender.asLangText("command-na") else count.toString()

    /**
     * 渲染 gc 详情:GC young/old 聚合 + 堆/非堆 + 各内存池。
     *
     * @param sender 命令发送者。
     * @param jvm JVM 指标。
     */
    private fun sendGc(sender: ProxyCommandSender, jvm: JvmMetrics) {
        sender.sendLang("command-gc-title")
        sender.sendLang("command-gc-young", jvm.gcYoungCount, ProbeFormat.millis(jvm.gcYoungTimeMs))
        sender.sendLang("command-gc-old", jvm.gcOldCount, ProbeFormat.millis(jvm.gcOldTimeMs))
        sender.sendLang(
            "command-gc-heap",
            ProbeFormat.bytes(jvm.heapUsedBytes),
            heapMaxText(sender, jvm.heapMaxBytes)
        )
        sender.sendLang(
            "command-gc-nonheap",
            ProbeFormat.bytes(jvm.nonHeapUsedBytes),
            heapMaxText(sender, jvm.nonHeapMaxBytes)
        )
        sender.sendLang("command-gc-pools-title")
        jvm.memoryPools.forEach { pool ->
            sender.sendLang(
                "command-gc-pool-line",
                pool.name,
                ProbeFormat.bytes(pool.usedBytes),
                heapMaxText(sender, pool.maxBytes)
            )
        }
    }

    /**
     * 渲染 proxy 详情:代理总在线 + 各子服在线(含 ping)+ 每玩家 ping Top-N + 玩家路由。
     *
     * @param sender 命令发送者。
     * @param proxy 代理端指标。
     */
    private fun sendProxy(sender: ProxyCommandSender, proxy: ProxyMetrics) {
        val na = sender.asLangText("command-na")
        sender.sendLang("command-proxy-title")
        sender.sendLang("command-proxy-total", proxy.totalOnline)
        sender.sendLang("command-proxy-backends-title")
        if (proxy.backends.isEmpty()) {
            sender.sendLang("command-proxy-backends-empty")
        } else {
            proxy.backends.forEach { backend ->
                // ping 未测到(-1)时显示 N/A;可达性含于 ping 列(不可达显示 N/A 已隐含)
                val pingText = if (backend.pingMs >= 0) "${backend.pingMs}ms" else na
                sender.sendLang("command-proxy-backend-line", backend.name, backend.online, pingText)
            }
        }

        // 每玩家 ping Top-N(按 RTT 升序取最低 N 个,异常值 -1 排最后)
        val pings = proxy.playerPings.orEmpty().sortedWith(compareBy({ it.pingMs }, { it.name }))
        sender.sendLang("command-proxy-pings-title", PROXY_PING_TOP_N)
        if (pings.isEmpty()) {
            sender.sendLang("command-proxy-pings-empty")
        } else {
            pings.take(PROXY_PING_TOP_N).forEach { pp ->
                val text = if (pp.pingMs >= 0) pp.pingMs else na
                sender.sendLang("command-proxy-ping-line", pp.name, text)
            }
        }

        // 玩家路由(玩家 → 子服)
        sender.sendLang("command-proxy-routes-title")
        val routes = proxy.playerRoutes.orEmpty()
        if (routes.isEmpty()) {
            sender.sendLang("command-proxy-routes-empty")
        } else {
            routes.forEach { route ->
                sender.sendLang("command-proxy-route-line", route.name, route.server)
            }
        }
    }

    /**
     * 渲染 ping 分布:逐区间桶输出在线人数。
     *
     * @param sender 命令发送者。
     * @param distribution 各 ping 区间桶;为 null(无在线玩家或版本不支持)时提示暂无数据。
     */
    private fun sendPing(sender: ProxyCommandSender, distribution: List<PingBucket>?) {
        if (distribution.isNullOrEmpty()) {
            sender.sendLang("command-ping-empty")
            return
        }
        sender.sendLang("command-ping-title")
        distribution.forEach { bucket ->
            sender.sendLang("command-ping-line", bucket.label, bucket.count)
        }
    }

    /**
     * 渲染 http 近期外呼明细(倒序:最新在前)。
     *
     * 每行:插件、方法、URL(已脱敏)、响应码、耗时、触发处(首个应用层栈帧)。
     *
     * @param sender 命令发送者。
     * @param calls 近期外呼(已倒序)。
     */
    private fun sendHttp(sender: ProxyCommandSender, calls: List<HttpCall>) {
        sender.sendLang("command-http-title", calls.size)
        calls.forEach { c ->
            val code = when {
                c.responseCode >= 0 -> c.responseCode.toString()
                c.error -> "ERR"
                else -> "-"
            }
            val caller = c.callerFrames.firstOrNull { isAppFrame(it) } ?: c.callerFrames.firstOrNull() ?: "-"
            sender.sendLang("command-http-line", c.plugin, c.method, c.url, code, c.durationMs, caller)
        }
    }

    /** `/probe proxy`每玩家 ping 展示条数。 */
    private const val PROXY_PING_TOP_N = 10

    /** 是否"应用层"栈帧(排除 JDK/JVM 帧),用于挑选外呼的触发处。 */
    private fun isAppFrame(frame: String): Boolean =
        !(frame.startsWith("java.") || frame.startsWith("sun.") || frame.startsWith("jdk.") || frame.startsWith("javax."))

    /** `/probe http`展示的近期外呼条数。 */
    private const val HTTP_DISPLAY_LIMIT = 20

    /** `/probe mcp`的两段式动作字面量(Arthas 级开关)。 */
    private const val ARTHAS_ON = "arthas on"

    /** `/probe mcp`的两段式动作字面量(Arthas 级关闭)。 */
    private const val ARTHAS_OFF = "arthas off"

    /** `/probe mcp`的补全候选(与 execute 内的分支保持一致)。 */
    private val MCP_ACTIONS = listOf("on", "off", "status", ARTHAS_ON, ARTHAS_OFF)

    /** `/probe forensics`的补全候选(与 execute 内的分支保持一致)。 */
    private val FORENSICS_ACTIONS = listOf("on", "off", "status")

    /**
     * 内存"最大值"文案:-1(JVM 约定的"无上限")时显示无上限文案,否则为可读字节数。
     *
     * @param sender 命令发送者(用于取 i18n 文案)。
     * @param maxBytes 最大字节数;-1 表示无上限。
     * @return 可读的最大值文案。
     */
    private fun heapMaxText(sender: ProxyCommandSender, maxBytes: Long): String =
        if (maxBytes < 0) sender.asLangText("command-unlimited") else ProbeFormat.bytes(maxBytes)
}
