package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCapabilities
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandRegistry
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneModeService
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneRuntime
import top.wcpe.mc.plugin.serverprobe.core.control.LocalListenerGate
import top.wcpe.mc.plugin.serverprobe.core.control.ProbeMode
import top.wcpe.mc.plugin.serverprobe.core.json.JsonObject
import top.wcpe.mc.plugin.serverprobe.core.testsupport.DelayedModeDecision
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testJsonObject
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import top.wcpe.mc.plugin.serverprobe.api.ProbeReadApi
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.AggregatedMetrics
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.MetricSnapshot
import top.wcpe.mc.plugin.serverprobe.api.model.startup.StartupProfile

/**
 * 校验端点级开关的状态语义。
 *
 * 未启动时验证幂等；用临时目录与回环端口验证桥和本地监听并存时的生命周期及审计。
 */
class McpControlPlaneToggleTest {

    @Test
    fun `初始状态未运行且关闭返回 false`() {
        val plane = controlPlane()

        assertFalse(plane.running)
        // 未运行时关闭必须是空操作并回报 false，供命令层区分"确实关了"与"本来就没开"。
        assertFalse(plane.disable())
    }

    @Test
    fun `重复关闭保持幂等不抛异常`() {
        val plane = controlPlane()

        assertFalse(plane.disable())
        assertFalse(plane.disable())

        assertFalse(plane.running)
    }

    @Test
    fun `桥先启动时切换监听不会关闭桥的工件与审计`(@TempDir dir: Path) {
        val port = ServerSocket(0).use { it.localPort }
        withRuntime(dir, port) { plane, trail ->
            val bridge = plane.bridgeDispatcher()
            val workspace = plane.mcpArtifactWorkspaceRegistry.current()!!
            val outcome = plane.enable()
            assertTrue(outcome.success, outcome.message)
            assertTrue(plane.disable())
            assertBridgeAvailable(bridge, trail)
            assertSame(workspace, plane.mcpArtifactWorkspaceRegistry.current())
        }
    }

    @Test
    fun `监听在登记时被回撤不得报告成功且不影响桥`(@TempDir dir: Path) {
        withRuntime(dir, ServerSocket(0).use { it.localPort }) { plane, trail ->
            val bridge = plane.bridgeDispatcher()
            // 模拟允许绑定后、监听句柄正式登记前已经发生过回撤。
            LocalListenerGate.reconcileManaged()
            assertFalse(plane.enable().success)
            assertFalse(plane.running)
            assertBridgeAvailable(bridge, trail)
        }
    }

    @Test
    fun `监听端口占用时桥仍能执行并继续审计`(@TempDir dir: Path) {
        ServerSocket(0).use { occupied ->
            withRuntime(dir, occupied.localPort) { plane, trail ->
                val bridge = plane.bridgeDispatcher()
                val workspace = plane.mcpArtifactWorkspaceRegistry.current()!!
                assertFalse(plane.enable().success)
                assertBridgeAvailable(bridge, trail)
                assertSame(workspace, plane.mcpArtifactWorkspaceRegistry.current())
            }
        }
    }

    @Test
    fun `托管模式晚到仍挂载本地已启用的 MCP 桥`(@TempDir dir: Path) {
        withRuntime(dir, 0) { plane, _ ->
            ProbeConfig.conf = testConfiguration(mapOf("mcp.enabled" to true))
            val ready = CountDownLatch(1)
            val decision = DelayedModeDecision { ready.await(it, TimeUnit.MILLISECONDS) }
            val service = McpBridgeService().apply {
                commandRegistry = BridgeCommandRegistry()
                controlPlane = plane
                modeService = ControlPlaneModeService()
                modeReadiness = decision::awaitReady
            }
            try {
                service.start()
                val worker = decision.awaitRetry()
                assertFalse(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE))
                ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
                ready.countDown()
                worker.join(5_000)
                assertFalse(worker.isAlive)
                assertTrue(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE))
                assertFalse(plane.running)
            } finally {
                ready.countDown()
                service.stop()
            }
            assertFalse(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE))
        }
    }

    @Test
    fun `停桥不关闭仍在监听的本地端点`(@TempDir dir: Path) {
        val port = ServerSocket(0).use { it.localPort }
        withRuntime(dir, port) { plane, _ ->
            plane.bridgeDispatcher()
            val service = McpBridgeService().apply {
                controlPlane = plane
                commandRegistry = BridgeCommandRegistry()
            }
            assertTrue(service.mount { top.wcpe.mc.plugin.serverprobe.api.bridge.BridgeCommandResult.ok("") })
            try {
                assertTrue(plane.enable().success)
            } finally {
                service.stop()
            }
            assertTrue(plane.running)
        }
    }

    @Test
    fun `运行期先关闭后停服仍在锁外等待在途审计`(@TempDir dir: Path) {
        withRuntime(dir, ServerSocket(0).use { it.localPort }) { plane, trail ->
            assertTrue(plane.enable().success)
            assertTrue(trail.tryReserve())
            assertTrue(plane.disable())
            assertShutdownDrains(plane, trail)
        }
    }

    @Test
    fun `桥持有运行期时直接停服也排空在途审计`(@TempDir dir: Path) {
        withRuntime(dir, 0) { plane, trail ->
            plane.bridgeDispatcher()
            assertTrue(trail.tryReserve())
            assertShutdownDrains(plane, trail)
        }
    }

    @Test
    fun `MCP 仅在配置开关变化时替换临时开关且监听参数可重载`(@TempDir dir: Path) {
        val port = ServerSocket(0).use { it.localPort }
        withRuntime(dir, port) { plane, _ ->
            val workspace = plane.mcpArtifactWorkspaceRegistry.current()
            plane.reconfigure()
            assertFalse(plane.running)
            assertTrue(plane.enable().success)
            ProbeConfig.conf = testConfiguration(mapOf("mcp.port" to port, "debug" to true))
            plane.reconfigure()
            assertTrue(plane.running)
            val nextPort = ServerSocket(0).use { it.localPort }
            ProbeConfig.conf = testConfiguration(mapOf("mcp.enabled" to true, "mcp.port" to nextPort))
            plane.reconfigure()
            assertTrue(plane.running)
            ServerSocket(port).close()
            assertThrows<java.net.BindException> { ServerSocket(nextPort).use { } }
            assertSame(workspace, plane.mcpArtifactWorkspaceRegistry.current())
            assertTrue(plane.disable())
            plane.reconfigure()
            assertFalse(plane.running)
            ServerSocket(nextPort).close()
            ProbeConfig.conf = testConfiguration()
            plane.reconfigure()
            ProbeConfig.conf = testConfiguration(mapOf("mcp.enabled" to true, "mcp.port" to port))
            plane.reconfigure()
            assertTrue(plane.running)
            ProbeConfig.conf = testConfiguration()
            plane.reconfigure()
            assertFalse(plane.running)
        }
    }

    @Test
    fun `托管 MCP 重载只开桥，撤销回环豁免关闭本地监听`(@TempDir dir: Path) {
        val port = ServerSocket(0).use { it.localPort }
        withRuntime(dir, port) { plane, _ ->
            val service = McpBridgeService().apply {
                modeService = ControlPlaneModeService()
                commandRegistry = BridgeCommandRegistry()
                controlPlane = plane
            }
            fun reload(enabled: Boolean, loopback: Boolean) {
                ProbeConfig.conf = testConfiguration(
                    mapOf("mcp.enabled" to enabled, "mcp.port" to port, "mcp.managed-loopback-enabled" to loopback),
                )
                plane.reconfigure()
                service.reconfigure()
            }
            ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
            try {
                reload(true, false)
                assertFalse(plane.running)
                assertTrue(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE))
                reload(true, true)
                assertTrue(plane.running)
                reload(true, false)
                assertFalse(plane.running)
                assertTrue(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE))
                reload(false, false)
                assertFalse(BridgeCapabilities.snapshot().contains(BridgeCapabilities.CAP_MCP_BRIDGE))
                assertNull(plane.mcpArtifactWorkspaceRegistry.current())
            } finally {
                service.stop()
            }
        }
    }

    private fun assertShutdownDrains(plane: McpControlPlane, trail: McpAuditTrail) {
        val workers = Executors.newFixedThreadPool(2)
        val stopping = CountDownLatch(1)
        try {
            val stop = workers.submit {
                stopping.countDown()
                plane.stop()
            }
            try {
                assertTrue(stopping.await(3, TimeUnit.SECONDS))
                assertThrows<TimeoutException> { stop.get(200, TimeUnit.MILLISECONDS) }
                assertFalse(workers.submit<Boolean> { synchronized(plane) { plane.running } }.get(1, TimeUnit.SECONDS))
            } finally {
                trail.recordReserved(McpAuditRecord("bridge", "example", null, 1, "FAILED", "{}"))
            }
            stop.get(3, TimeUnit.SECONDS)
            assertTrue(trail.drained)
            assertTrue(trail.fileContent().contains("example"))
            assertFalse(plane.enable().success)
        } finally {
            workers.shutdownNow()
        }
    }

    private fun assertBridgeAvailable(bridge: McpJsonRpcDispatcher, trail: McpAuditTrail) {
        val request = testJsonObject(mapOf("jsonrpc" to "2.0", "method" to "tools/call", "id" to 7, "params" to mapOf("name" to "example")))
        val response = bridge.dispatch(request, "bridge:test")!!
        assertTrue(response.containsKey("result"), response.toString())
        trail.flush()
        assertEquals(1, trail.fileContent().lineSequence().count { it.contains("bridge:test") })
    }

    private fun withRuntime(dir: Path, port: Int, run: (McpControlPlane, McpAuditTrail) -> Unit) {
        ControlPlaneRuntime.reset()
        LocalListenerGate.clearBoundForTest()
        ProbeConfig.conf = testConfiguration(mapOf("mcp.host" to "127.0.0.1", "mcp.port" to port))
        val plane = controlPlane().apply {
            platformControl = PlatformControlRegistry()
            arthasControl = ArthasControlRegistry()
            mcpToolProviderRegistry = McpToolProviderRegistry().apply {
                register(object : McpToolProvider {
                    override fun tools() = listOf(McpTool("example", "示例"))
                    override fun call(name: String, arguments: JsonObject?): Map<String, Any?> = emptyMap()
                })
            }
        }
        plane.ensureRuntime(dir)
        val trail = McpControlPlane::class.java.getDeclaredField("auditTrail").apply { isAccessible = true }.get(plane) as McpAuditTrail
        try {
            run(plane, trail)
        } finally {
            plane.stop()
            trail.close()
            ControlPlaneRuntime.reset()
            LocalListenerGate.clearBoundForTest()
            ProbeConfig.conf = testConfiguration()
        }
        assertNull(plane.mcpArtifactWorkspaceRegistry.current())
    }

    /**
     * 构造仅注入必需协作者的控制面。
     *
     * 其余 `lateinit`字段（平台控制、Arthas 控制、工具提供者注册表）只在启动服务时读取，
     * 本测试不触发启动，故无需装配。
     */
    private fun controlPlane(): McpControlPlane = McpControlPlane().apply {
        readApi = FakeReadApi()
        mcpArtifactWorkspaceRegistry = McpArtifactWorkspaceRegistry()
    }

    /** 最小只读 API 替身：本测试不读取快照，全部返回空值。 */
    private class FakeReadApi : ProbeReadApi {
        override fun latestSnapshot(): MetricSnapshot? = null
        override fun recentSnapshots(limit: Int): List<MetricSnapshot> = emptyList()
        override fun recentSnapshotsSince(sinceMs: Long): List<MetricSnapshot> = emptyList()
        override fun aggregated(windowSize: Int): AggregatedMetrics =
            AggregatedMetrics.builder().windowSampleCount(0).build()
        override fun lastStartupProfile(): StartupProfile? = null
        override fun historyStartupProfiles(limit: Int): List<StartupProfile> = emptyList()
        override fun lastStartupComparisonSummary(): String? = null
    }
}
