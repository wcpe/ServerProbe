package top.wcpe.mc.plugin.serverprobe.core.config

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.collector.JvmMetricsCollector
import top.wcpe.mc.plugin.serverprobe.core.collector.periodicDeadlockCount
import top.wcpe.mc.plugin.serverprobe.core.control.ConfigTier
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
    fun `区块批量遵守模式覆盖和托管优先级，拒绝越界设置`() {
        val key = "world.chunks-per-tick"
        assertEquals(64, ProbeConfig.worldChunksPerTick())
        RuntimeConfigHooks.change(testConfiguration(mapOf(key to 32, "profiles.debug.$key" to 7)), null)
        assertEquals(32, ProbeConfig.worldChunksPerTick())
        RuntimeConfigHooks.setDebug(true)
        assertEquals(7, ProbeConfig.worldChunksPerTick())
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        ManagedConfigStore.replace(mapOf(key to 16))
        assertEquals(16, ProbeConfig.worldChunksPerTick())
        assertEquals(ConfigTier.GUARDED, ConfigTier.tierOf(key))
        for (invalid in listOf(0, 1025, 1.5, "错误")) {
            assertTrue(ConfigTier.validate(key, invalid) != null)
            assertThrows(IllegalArgumentException::class.java) {
                RuntimeConfigHooks.validate(testConfiguration(mapOf("profiles.prod.$key" to invalid)))
            }
        }
        for (valid in listOf(1, 1024)) {
            assertNull(ConfigTier.validate(key, valid))
            RuntimeConfigHooks.validate(testConfiguration(mapOf(key to valid)))
        }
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

    @Test
    fun `周期死锁检测只在调试模式发起且随开关恢复`() {
        val reader = JvmMetricsCollector()
        var calls = 0
        fun count(): Int = periodicDeadlockCount {
            calls++
            longArrayOf(7, 9)
        }
        assertEquals(-1, count())
        assertEquals(-1, reader.collect().deadlockedThreadCount)
        assertEquals(0, calls)
        RuntimeConfigHooks.setDebug(true)
        assertEquals(2, count())
        assertEquals(0, periodicDeadlockCount { null })
        RuntimeConfigHooks.setDebug(false)
        assertEquals(-1, count())
        assertEquals(-1, reader.collect().deadlockedThreadCount)
        assertEquals(1, calls)
    }

    @Test
    fun `调试配置可热停检查且托管开关不能越过生产模式`() {
        val config = testConfiguration(mapOf(
            "debug" to true,
            "deadlock.enabled" to true,
            "profiles.debug.deadlock.enabled" to false,
            "profiles.prod.deadlock.enabled" to true,
        ))
        RuntimeConfigHooks.change(config, null)
        assertEquals(-1, periodicDeadlockCount { error("调试配置已关闭检测") })
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        ManagedConfigStore.replace(mapOf("deadlock.enabled" to true))
        assertEquals(1, periodicDeadlockCount { longArrayOf(7) })
        ManagedConfigStore.replace(mapOf("deadlock.enabled" to true, "debug" to false))
        assertEquals(-1, periodicDeadlockCount { error("生产模式不得检测") })
        RuntimeConfigHooks.setDebug(true)
        ManagedConfigStore.replace(mapOf("deadlock.enabled" to false))
        assertEquals(-1, periodicDeadlockCount { error("托管开关已关闭") })
        RuntimeConfigHooks.change(testConfiguration(), null)
        assertFalse(ProbeConfig.deadlockEnabled())
    }

    @Test
    fun `死锁检测不可用时保留未知读数且下轮可重试`() {
        RuntimeConfigHooks.setDebug(true)
        assertEquals(-1, periodicDeadlockCount { throw UnsupportedOperationException() })
        assertEquals(-1, periodicDeadlockCount { throw SecurityException() })
        assertEquals(0, periodicDeadlockCount { null })
        assertEquals(2, periodicDeadlockCount { longArrayOf(1, 2) })
    }
}
