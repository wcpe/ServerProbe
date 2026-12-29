package top.wcpe.mc.plugin.serverprobe.core.alert

import top.wcpe.mc.plugin.serverprobe.api.model.metrics.MetricSnapshot
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostEnable
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service

/**
 * 告警引擎。
 *
 * 由 [top.wcpe.mc.plugin.serverprobe.core.orchestrator.MetricOrchestrator] 在每次采集末尾调用 [evaluate],
 * 对照规则集判定各指标是否越线,并经 [AlertChannelRegistry] 广播触发/恢复事件给所有已注册通道。
 *
 * ## 防抖与恢复(每条规则独立状态机)
 * 每条规则维护一个 [RuleState](连续越线计数 + 是否已触发):
 * - **触发**:连续越线达到 [AlertRule.sustainCycles] 个采集周期且当前未触发 → 置触发态并广播一次触发事件;
 * - **恢复**:已触发状态下首次未越线 → 置正常态并广播一次恢复事件,清零计数;
 * - **防重**:已触发后持续越线**不重复**广播,直至恢复后再次满足条件;
 * - **数据缺失([AlertType.extract] 返回 null)**:重置连续越线计数(避免 N/A 期间累计误触发);
 *   且**即便此前处于触发态也只清状态、不广播恢复事件**——数据缺失(如代理端无 TPS、采集瞬时缺值)
 *   不能等同于"指标已恢复正常",以免误报恢复。
 *
 * ## 线程模型:串行无锁
 * [evaluate] 仅由编排层的**单一异步采集线程**串行调用(同一时刻不并发),故 [RuleState] 为可变普通字段、
 * 无需加锁。规则变化时整组替换，进行中的采集不会向新规则写入旧的防抖计数。
 *
 * 生命周期:作为 IOC [Service] 由容器管理;[buildRules] 于 [PostEnable] 读取配置构建规则集
 * (此时 `config.yml`已注入)。
 */
@Service
class AlertEngine {

    /** 告警通道注册中心,广播事件经其 [AlertChannelRegistry.channels] 分发。 */
    @Inject
    lateinit var channelRegistry: AlertChannelRegistry

    private class RuleSet(val rules: List<RuleHolder>) {
        var previous: MetricSnapshot? = null
    }

    @Volatile
    private var current = RuleSet(emptyList())

    private var registered = false

    /**
     * 启动画像总时长取值函数(供 [AlertType.STARTUP_SLOW] 取数;FR-29)。
     *
     * 刻意用函数注入而非直接依赖 Holder:代理端无画像生产者时由装配侧传 null 来源,
     * 引擎与"画像在快照之外"的数据源解耦。默认恒 null(未注入=N/A,规则不触发)。
     */
    @Volatile
    private var startupTotalMsProvider: () -> Long? = { null }

    /**
     * 启动画像持有者(required=false):平台监听器在服务器就绪时写入;代理端实例存在但恒为 null。
     * 注入成功后据此装配 [startupTotalMsProvider](见 [buildRules]),持有者缺失时规则恒 N/A。
     */
    @Inject(required = false)
    var startupProfileHolder: top.wcpe.mc.plugin.serverprobe.core.startup.StartupProfileHolder? = null

    /**
     * 用给定规则集装配引擎:过滤掉未启用的规则,为每条配一份初始 [RuleState]。
     *
     * 抽出独立方法以解耦"规则来源"与"装配逻辑"——生产路径由 [buildRules] 从配置取,
     * 测试可经 [configureForTest] 直接传入,避免依赖 IOC/配置。
     *
     * @param ruleList 待装配的规则集(含未启用项,内部过滤)。
     */
    private fun installRules(ruleList: List<AlertRule>) {
        val active = ruleList.filter { it.enabled }
        // 无关配置变更不应导致已触发告警再次广播。
        if (active == current.rules.map { it.rule }) return
        current = RuleSet(active.map { RuleHolder(it, RuleState()) })
    }

    /**
     * 测试专用装配:直接注入通道注册中心与规则集,绕过 IOC 与 [ProbeConfig]。
     *
     * 仅供单元测试在无容器环境下驱动 [evaluate] 验证防抖/恢复等行为;生产代码勿调用。
     *
     * @param channelRegistry 通道注册中心(测试可注册 fake 通道捕获事件)。
     * @param ruleList 规则集(含未启用项,内部按 [AlertRule.enabled] 过滤)。
     */
    internal fun configureForTest(channelRegistry: AlertChannelRegistry, ruleList: List<AlertRule>) {
        this.channelRegistry = channelRegistry
        installRules(ruleList)
    }

    /**
     * 注入启动画像总时长来源(FR-29 启动超基线规则的数据源)。
     *
     * 由装配侧在启动期调用一次;代理端(无画像生产者)不注入,规则恒 N/A。
     * 引擎仅在异步采集线程读取该 provider,注入时序在首个采集周期之前。
     *
     * @param provider 返回最近一次启动画像总时长(毫秒)的取值函数;无画像时返回 null。
     */
    fun configureStartupSource(provider: () -> Long?) {
        startupTotalMsProvider = provider
    }

    /** 加载初始规则。告警关闭时仍保留重载钩子。 */
    @PostEnable
    @Synchronized
    fun buildRules() {
        startupProfileHolder?.let { holder -> configureStartupSource { holder.get()?.totalMs } }
        registered = true
        RuntimeConfigHooks.register(RELOAD_KEY, ::reconfigure)
        reconfigure()
        ProbeLogger.info("告警引擎生效规则数=${current.rules.size}")
    }

    @Synchronized
    fun reconfigure() {
        if (registered) installRules(if (ProbeConfig.alertEnabled()) ProbeConfig.alertRules() else emptyList())
    }

    @PreDestroy
    @Synchronized
    fun stop() {
        registered = false
        RuntimeConfigHooks.unregister(RELOAD_KEY)
        current = RuleSet(emptyList())
    }

    /**
     * 对一份快照执行一次告警判定,并按需广播触发/恢复事件。
     *
     * 流程见类 KDoc 的"防抖与恢复"。本方法不抛出异常:单条规则、单个通道的异常均被
     * runCatching 兜底并记日志,绝不中断其余规则的判定与其余通道的呈现(探针不成事故源)。
     *
     * @param snapshot 当前指标快照。
     */
    fun evaluate(snapshot: MetricSnapshot) {
        val batch = current
        if (batch.rules.isEmpty()) return
        // 差分基准在整轮判定期间恒为"上一次采集快照",全部规则判定完才整体前移。
        // 若在逐条判定中前移,首条规则判完基准即变成当前快照,其后每条速率类规则的
        // 时间差恒为 0 → 差分恒 N/A → 永不触发(FR-29 Old GC 频繁在生产规则序第 6 位,
        // 曾因此在真机连续高 GC 速率下静默不触发)。
        val previous = batch.previous
        for (holder in batch.rules) {
            if (current !== batch) return
            runCatching { evaluateRule(holder, snapshot, previous) }
                .onFailure { ProbeLogger.error("告警规则判定异常:${holder.rule.type}", it) }
        }
        batch.previous = snapshot
    }

    /**
     * 判定单条规则并驱动其状态机。
     *
     * 取值顺序:速率类类型(如 FR-29 Old GC 频繁)优先走跨快照差分 [AlertType.extractDifferential]
     * (由调用方传入整轮共用的上一次采集快照);数据源在快照之外的类型(如启动超基线)走
     * [AlertType.extractStartup];其余走单快照 [AlertType.extract]。三者皆不可用时按"数据缺失"处理
     * (清零计数、触发态仅清不发恢复)。
     *
     * @param holder 规则及其运行状态。
     * @param snapshot 当前指标快照。
     * @param previous 上一次采集快照;首采或引擎尚无历史时为 null(差分不可用)。
     */
    private fun evaluateRule(holder: RuleHolder, snapshot: MetricSnapshot, previous: MetricSnapshot?) {
        val rule = holder.rule
        val state = holder.state
        val value = when {
            previous != null -> rule.type.extractDifferential(snapshot, previous) ?: rule.type.extract(snapshot)
            else -> rule.type.extract(snapshot)
        } ?: rule.type.extractStartup(startupTotalMsProvider())
        if (value == null) {
            // 数据缺失:清零计数;若此前已触发,仅清状态不发恢复(N/A ≠ 恢复正常,避免误报)
            state.consecutiveViolations = 0
            state.firing = false
            return
        }
        if (rule.type.violated(value, rule.threshold)) {
            state.consecutiveViolations++
            // 达到持续周期且尚未处于触发态 → 置触发并广播一次(防重:已触发则不再发)
            if (!state.firing && state.consecutiveViolations >= rule.sustainCycles) {
                state.firing = true
                broadcast(AlertEvent(rule, firing = true, value = value, serverId = snapshot.serverId, timestampMs = snapshot.timestampMs))
            }
        } else {
            // 未越线:若此前处于触发态 → 置恢复并广播一次恢复事件
            if (state.firing) {
                state.firing = false
                broadcast(AlertEvent(rule, firing = false, value = value, serverId = snapshot.serverId, timestampMs = snapshot.timestampMs))
            }
            state.consecutiveViolations = 0
        }
    }

    /**
     * 把一次事件广播给所有已注册通道;单通道异常被隔离,不影响其余通道。
     *
     * @param event 待广播的告警事件。
     */
    private fun broadcast(event: AlertEvent) {
        for (channel in channelRegistry.channels) {
            runCatching { channel.publish(event) }
                .onFailure { ProbeLogger.warn("告警通道呈现失败:${channel.javaClass.name},${it.message}") }
        }
    }

    /**
     * 规则与其运行状态的绑定。
     *
     * @property rule 规则定义(只读)。
     * @property state 规则运行状态(可变,仅编排单线程访问)。
     */
    private data class RuleHolder(val rule: AlertRule, val state: RuleState)

    /**
     * 单条规则的运行状态(防抖/恢复状态机)。
     *
     * 仅由 [evaluate] 所在的单一编排线程串行读写,故无需同步。
     *
     * @property consecutiveViolations 当前连续越线的采集周期数。
     * @property firing 当前是否处于已触发(告警中)状态。
     */
    private class RuleState(
        var consecutiveViolations: Int = 0,
        var firing: Boolean = false
    )

    private companion object {
        const val RELOAD_KEY = "alerts"
    }
}
