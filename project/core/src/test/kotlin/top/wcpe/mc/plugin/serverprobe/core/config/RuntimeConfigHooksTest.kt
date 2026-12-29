package top.wcpe.mc.plugin.serverprobe.core.config

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneRuntime
import top.wcpe.mc.plugin.serverprobe.core.control.ProbeMode
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger

class RuntimeConfigHooksTest {
    @BeforeEach
    fun prepare() {
        ControlPlaneRuntime.reset()
        ManagedConfigState.reset()
        ManagedConfigStore.clear()
        ProbeConfig.conf = testConfiguration()
    }

    @AfterEach
    fun reset() {
        RuntimeConfigHooks.unregister("test")
        RuntimeConfigHooks.restartBridge = null
        prepare()
        RuntimeConfigHooks.setDebug(null)
    }

    @Test
    fun `旧配置的三个许可不再让 prod 启动诊断且 debug 不开放端口或写权限`() {
        ProbeConfig.conf = testConfiguration(mapOf("cpu.enabled" to true, "world.entity-types" to true, "http-monitor.enabled" to true))
        assertFalse(ProbeConfig.cpuEnabled())
        assertFalse(ProbeConfig.httpMonitorEnabled())
        assertFalse(ProbeConfig.worldEntityTypes())
        val changes = mutableListOf<Boolean>()
        RuntimeConfigHooks.register("test") { changes.add(ProbeConfig.cpuEnabled()) }
        RuntimeConfigHooks.setDebug(true)
        assertTrue(ProbeLogger.debugEnabled)
        assertTrue(ProbeConfig.cpuEnabled())
        assertTrue(ProbeConfig.worldEntityTypes())
        assertTrue(ProbeConfig.httpMonitorEnabled())
        assertFalse(ProbeConfig.mcpEnabled())
        assertFalse(ProbeConfig.networkForensicsEnabled())
        assertFalse(ProbeConfig.serverOpsWriteEnabled())
        RuntimeConfigHooks.setDebug(false)
        assertFalse(ProbeLogger.debugEnabled)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun `模式覆盖优先于公共参数并遵守 CPU 下限和单独开关`() {
        val view = testConfiguration(mapOf(
            "collect-period-ticks" to 120,
            "profiles.prod.collect-period-ticks" to 200,
            "profiles.debug.collect-period-ticks" to 40,
            "profiles.debug.cpu.sample-period-ticks" to 1,
            "profiles.debug.cpu.enabled" to false,
            "profiles.debug.mcp.enabled" to true,
        ))
        RuntimeConfigHooks.change(view, null)
        assertEquals(200, ProbeConfig.collectPeriodTicks())
        RuntimeConfigHooks.setDebug(true)
        assertEquals(40, ProbeConfig.collectPeriodTicks())
        assertEquals(20, ProbeConfig.cpuSamplePeriodTicks())
        assertFalse(ProbeConfig.cpuEnabled())
        assertFalse(ProbeConfig.mcpEnabled())
        RuntimeConfigHooks.change(testConfiguration(mapOf("collect-period-ticks" to 120)), null)
        assertFalse(ProbeConfig.debug())
        assertEquals(120, ProbeConfig.collectPeriodTicks())
    }

    @Test
    fun `本地组件拒绝配置时还原模式与已应用的任务`() {
        val old = ProbeConfig.conf
        val called = mutableListOf<Boolean>()
        RuntimeConfigHooks.register("test") {
            called.add(ProbeConfig.debug())
            check(!ProbeConfig.debug())
        }
        assertThrows(IllegalStateException::class.java) {
            RuntimeConfigHooks.change(testConfiguration(mapOf("debug" to true)), null)
        }
        assertEquals(listOf(true, false), called)
        assertSame(old, ProbeConfig.conf)
        assertFalse(ProbeLogger.debugEnabled)
    }

    @Test
    fun `独立桥地址和凭据先校验再停用旧连接`() {
        val view = mapOf("bridge.enabled" to true, "bridge.token" to "test-token", "bridge.url" to "ws://example.invalid")
        RuntimeConfigHooks.validateEndpoint(testConfiguration(view))
        for (entry in listOf("bridge.url" to "https://example.invalid", "bridge.token" to "", "bridge.url" to "ws:/bad")) {
            assertThrows(IllegalArgumentException::class.java) {
                RuntimeConfigHooks.validateEndpoint(testConfiguration(view + entry))
            }
        }
    }

    @Test
    fun `托管下发生效立即刷新且异常回退不推进配置版本`() {
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        val written = mutableListOf<Long>()
        val applier = ConfigPushApplier({ SelfCheckResult(true, true, true) }, { written.add(it.configVersion) })
        fun apply(v: Long, enabled: Boolean) = RuntimeConfigHooks.managed(true) { refresh ->
            applier.apply(ConfigPushPayload(v, v - 1, mapOf("debug" to enabled), emptyList(), "", ""), refresh)
        }
        val events = mutableListOf<Boolean>()
        RuntimeConfigHooks.register("test") {
            events.add(ProbeConfig.cpuEnabled())
            check(!ProbeConfig.cpuEnabled())
        }
        assertFalse(apply(1, true).applied)
        assertEquals(listOf(true, false), events)
        assertFalse(ProbeConfig.debug())
        assertTrue(written.isEmpty())
        RuntimeConfigHooks.unregister("test")
        assertTrue(apply(1, true).applied)
        assertTrue(ProbeConfig.cpuEnabled())
        assertTrue(apply(2, false).applied)
        assertFalse(ProbeConfig.cpuEnabled())
        assertEquals(listOf(1L, 2L), written)
    }
}
