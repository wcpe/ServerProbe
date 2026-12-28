package top.wcpe.mc.plugin.serverprobe.core.control

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.bridge.BridgeCommandResult
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCapabilities
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommand
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandRegistry
import top.wcpe.mc.plugin.serverprobe.core.bridge.MetricPushService
import top.wcpe.mc.plugin.serverprobe.core.config.ManagedConfigService
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.mcp.McpBridgeService
import top.wcpe.mc.plugin.serverprobe.core.testsupport.DelayedModeDecision
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * “stop 先到、装配后到”的行为契约（三个托管服务各一条）。
 *
 * 旧实现的共同病根：`stop()` 与装配走的是两把钥匙（或 stop 根本不拿锁）——
 * stop 先把标志置上后，装配线程仍会起线程、注册动作、声明能力位，
 * 得到“插件已停服却还在周期上报 / 指令仍指向已释放执行体”的残留。
 *
 * 这里不断言实现细节，只断言两件可观测的事：
 * 1. stop 先到 → 装配不注册动作、不起线程；
 * 2. 正常装配后 stop → 动作与能力位都被摘除（否则 `core.mcp` / `config_push` 仍可被分发到已停的执行体）。
 */
class ServiceStopRaceTest {

    @BeforeEach
    fun setUp() {
        ControlPlaneRuntime.reset()
        LocalListenerGate.clearBoundForTest()
        // 能力位是进程级单例：上一个用例可能已声明过，先摘干净才能断言“停后不存在”
        BridgeCapabilities.removeCapability(BridgeCapabilities.CAP_MCP_BRIDGE)
        // 配置是全局单例：给一份空配置，避免上一个用例的键泄漏进来
        ProbeConfig.conf = testConfiguration()
    }

    @AfterEach
    fun tearDown() {
        ControlPlaneRuntime.reset()
        LocalListenerGate.clearBoundForTest()
        BridgeCapabilities.removeCapability(BridgeCapabilities.CAP_MCP_BRIDGE)
    }

    /** 两个消费者都已经超时一轮，后到的托管判定仍应注册动作并启动周期上报。 */
    @Test
    fun `托管模式晚到仍装配指标推送和配置上报`() {
        val ready = CountDownLatch(1)
        val metricDecision = DelayedModeDecision { ready.await(it, TimeUnit.MILLISECONDS) }
        val configDecision = DelayedModeDecision { ready.await(it, TimeUnit.MILLISECONDS) }
        val registry = BridgeCommandRegistry()
        val mode = ControlPlaneModeService()
        val metrics = MetricPushService().apply {
            commandRegistry = registry
            modeService = mode
            modeReadiness = metricDecision::awaitReady
        }
        val config = ManagedConfigService().apply {
            commandRegistry = registry
            modeService = mode
            modeReadiness = configDecision::awaitReady
        }
        try {
            metrics.start()
            config.start()
            val workers = listOf(metricDecision.awaitRetry(), configDecision.awaitRetry())
            assertNull(registry.dispatchCoreAction(command(METRICS_NOW)))
            assertNull(registry.dispatchCoreAction(command(CONFIG_PUSH)))
            ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
            ready.countDown()
            workers.forEach { awaitBootstrap(it) }
            assertNotNull(registry.dispatchCoreAction(command(METRICS_NOW)))
            assertNotNull(registry.dispatchCoreAction(command(CONFIG_PUSH)))
            assertTrue(threadAlive(METRIC_PUSH_THREAD))
            assertTrue(threadAlive(CONFIG_STATE_THREAD))
        } finally {
            ready.countDown()
            metrics.stop()
            config.stop()
        }
        assertFalse(threadAlive(METRIC_PUSH_THREAD))
        assertFalse(threadAlive(CONFIG_STATE_THREAD))
    }

    /** 停机时模式服务尚未给出结论，装配线程也必须退出。 */
    @Test
    fun `指标推送停机取消未决的托管判定`() {
        val service = MetricPushService()
        service.commandRegistry = BridgeCommandRegistry()
        service.modeService = ControlPlaneModeService()
        val decision = DelayedModeDecision(service.modeService::awaitReady)
        service.modeReadiness = decision::awaitReady
        val worker = try {
            service.start()
            decision.awaitRetry()
        } finally {
            service.stop()
        }
        awaitBootstrap(worker)
        assertNull(service.commandRegistry.dispatchCoreAction(command(METRICS_NOW)))
    }

    // ── 指标推送 ──

    /** 正常装配：`metrics_now` 被注册，推送线程起来；stop 后两者都消失。 */
    @Test
    fun `指标推送停止后注销动作并停掉线程`() {
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        val registry = BridgeCommandRegistry()
        val service = MetricPushService()
        service.commandRegistry = registry
        service.modeService = ControlPlaneModeService()
        val bootstrap = CompletableFuture<Thread>()
        service.modeReadiness = { bootstrap.complete(Thread.currentThread()) }

        try {
            service.start()
            awaitBootstrap(bootstrap.get(WAIT_MS, TimeUnit.MILLISECONDS))
            assertNotNull(registry.dispatchCoreAction(command(METRICS_NOW)), "托管模式下应当注册 metrics_now")
            assertTrue(threadAlive(METRIC_PUSH_THREAD), "装配完成后应启动推送线程")
        } finally {
            service.stop()
        }

        assertNull(registry.dispatchCoreAction(command(METRICS_NOW)), "stop 后不得再分发 metrics_now")
        assertFalse(threadAlive(METRIC_PUSH_THREAD), "stop 后不得留下推送线程")
    }

    /** stop 先到：装配不得注册动作、不得起线程。 */
    @Test
    fun `指标推送的 stop 先到时不再装配`() {
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        val registry = BridgeCommandRegistry()
        val service = MetricPushService()
        service.commandRegistry = registry
        service.modeService = ControlPlaneModeService()
        val bootstrap = CompletableFuture<Thread>()
        service.modeReadiness = { bootstrap.complete(Thread.currentThread()) }

        service.stop()
        service.start()

        awaitBootstrap(bootstrap.get(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse(threadAlive(METRIC_PUSH_THREAD), "stop 先到后不得起推送线程")
        assertNull(registry.dispatchCoreAction(command(METRICS_NOW)), "stop 先到后不得注册 metrics_now")
    }

    // ── 托管配置 ──

    /** 装配后 stop：`config_push` 被注销（否则停服后指令仍会落到已停的服务上）。 */
    @Test
    fun `配置服务停止后注销 config_push`() {
        val registry = BridgeCommandRegistry()
        val service = ManagedConfigService()
        service.commandRegistry = registry

        assertTrue(service.install(ProbeMode.MANAGED), "托管模式下应装配成功")
        assertNotNull(registry.dispatchCoreAction(command(CONFIG_PUSH)), "装配后应当注册 config_push")

        service.stop()

        assertNull(registry.dispatchCoreAction(command(CONFIG_PUSH)), "stop 后不得再分发 config_push")
    }

    /** stop 先到：不得注册 `config_push`，也不得起上报线程。 */
    @Test
    fun `配置服务的 stop 先到时不再装配`() {
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        val registry = BridgeCommandRegistry()
        val service = ManagedConfigService()
        service.commandRegistry = registry
        service.modeService = ControlPlaneModeService()
        val bootstrap = CompletableFuture<Thread>()
        service.modeReadiness = { bootstrap.complete(Thread.currentThread()) }

        service.stop()
        service.start()

        awaitBootstrap(bootstrap.get(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse(threadAlive(CONFIG_STATE_THREAD), "stop 先到后不得起上报线程")
        assertNull(registry.dispatchCoreAction(command(CONFIG_PUSH)), "stop 先到后不得注册 config_push")
    }

    // ── MCP 经桥 ──

    /** 挂载后 stop：动作与能力位一起摘除（否则控制面会继续调一个已释放的工具面）。 */
    @Test
    fun `MCP 挂载后停止会摘掉动作与能力位`() {
        val registry = BridgeCommandRegistry()
        val service = McpBridgeService()
        service.commandRegistry = registry

        assertTrue(service.mount { BridgeCommandResult.ok("ok") }, "未停止时挂载应当成功")
        assertTrue(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE), "挂载后应声明能力位")
        assertNotNull(registry.dispatchCoreAction(command(MCP_ACTION)), "挂载后应当能分发 core.mcp")

        service.stop()

        assertNull(registry.dispatchCoreAction(command(MCP_ACTION)), "stop 后不得再分发 core.mcp")
        assertFalse(
            BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE),
            "stop 后不得再声明 mcp_bridge 能力位",
        )
    }

    /** stop 先到：挂载直接放弃，一样都不注册。 */
    @Test
    fun `MCP 的 stop 先到时挂载直接放弃`() {
        val registry = BridgeCommandRegistry()
        val service = McpBridgeService()
        service.commandRegistry = registry

        service.stop()

        assertFalse(service.mount { BridgeCommandResult.ok("ok") }, "stop 先到时挂载必须放弃")
        assertNull(registry.dispatchCoreAction(command(MCP_ACTION)), "stop 先到后不得注册 core.mcp")
        assertFalse(
            BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE),
            "stop 先到后不得声明能力位",
        )
    }

    /** 构造一条只用于分发的命令（执行体会失败，但“能不能被分发”才是本类要验的）。 */
    private fun command(action: String): BridgeCommand = BridgeCommand(action, "", "", "req-$action")

    /** readiness 在装配开始时触发。等实际装配线程退出后再校验注册或停止的结果。 */
    private fun awaitBootstrap(thread: Thread) {
        thread.join(WAIT_MS)
        assertFalse(thread.isAlive, "装配线程未结束")
    }

    private fun threadAlive(name: String): Boolean =
        Thread.getAllStackTraces().keys.any { it.isAlive && it.name == name }

    private companion object {
        private const val WAIT_MS = 2_000L
        private const val METRICS_NOW = "metrics_now"
        private const val CONFIG_PUSH = "config_push"
        private const val MCP_ACTION = "mcp"
        private const val METRIC_PUSH_THREAD = "ServerProbe-MetricPush"
        private const val CONFIG_STATE_THREAD = "ServerProbe-ConfigState"
    }
}
