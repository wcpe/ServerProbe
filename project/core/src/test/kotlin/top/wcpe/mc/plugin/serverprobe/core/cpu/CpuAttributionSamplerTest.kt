package top.wcpe.mc.plugin.serverprobe.core.cpu

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.config.ManagedConfigStore
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneRuntime
import top.wcpe.mc.plugin.serverprobe.core.control.ProbeMode
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration
import java.lang.management.ManagementFactory
import java.lang.management.ThreadInfo
import java.lang.management.ThreadMXBean
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit

/** 使用可控制执行时机的异步调度替身，避免测试依赖服务器和墙钟。 */
class CpuAttributionSamplerTest {
    private class Task(val period: Long, val run: () -> Unit) {
        var cancelled = false
    }

    private val tasks = mutableListOf<Task>()
    private val config = mutableMapOf<String, Any>("cpu.enabled" to true, "cpu.window-rounds" to 2)
    private var now = 0L
    private val sampler = CpuAttributionSampler()
    private val loader = URLClassLoader(arrayOf(javaClass.protectionDomain.codeSource.location), null)

    @BeforeEach
    fun setUp() {
        ControlPlaneRuntime.reset()
        ManagedConfigStore.clear()
        ProbeConfig.conf = testConfiguration(config)
        sampler.registry = PluginClassLoaderRegistry()
        sampler.nanoTime = { now }
        sampler.scheduleAsync = { period, action ->
            val task = Task(period, action)
            tasks.add(task)
            Runnable { task.cancelled = true }
        }
    }

    @AfterEach
    fun tearDown() {
        sampler.stop()
        loader.close()
        ManagedConfigStore.clear()
        ControlPlaneRuntime.reset()
    }

    @Test
    fun `旧配置开启 CPU 但未开调试时只允许手动单次异步抓取并限频`() {
        sampler.registry.register("TestPlugin", loader)
        var calls = 0
        sampler.threadBeanProvider = {
            calls++
            ManagementFactory.getThreadMXBean()
        }
        sampler.start()
        assertFalse(sampler.isSampling())
        assertTrue(tasks.isEmpty())
        assertTrue(sampler.snapshot(10).isEmpty())
        assertTrue(sampler.sampleOnce())
        assertFalse(sampler.sampleOnce())
        assertEquals(0L, tasks.single().period)
        assertEquals(0, calls)
        tasks.single().run()
        assertEquals(1, calls)
        assertEquals("TestPlugin", sampler.snapshot(10).single().plugin)
        assertFalse(sampler.isSampling())
        assertFalse(sampler.sampleOnce())
        now += TimeUnit.SECONDS.toNanos(1)
        assertTrue(sampler.sampleOnce())
        sampler.stop()
        assertTrue(tasks.last().cancelled)
        tasks.last().run()
        assertEquals(1, calls)
        assertTrue(sampler.snapshot(10).isEmpty())
        assertFalse(sampler.sampleOnce())
    }

    @Test
    fun `托管模式启停和调参仅保留最新任务 旧回调与销毁后重载均无效`() {
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        sampler.registry.register("TestPlugin", loader)
        var calls = 0
        sampler.threadBeanProvider = { calls++; ManagementFactory.getThreadMXBean() }
        sampler.start()
        ManagedConfigStore.replace(mapOf("debug" to true, "cpu.enabled" to true, "cpu.sample-period-ticks" to 40))
        sampler.reconfigure()
        sampler.reconfigure()
        assertTrue(sampler.isSampling())
        assertEquals(40L, tasks.single().period)
        tasks.first().run()
        assertEquals(1, calls)
        ManagedConfigStore.replace(mapOf("debug" to true, "cpu.sample-period-ticks" to 60, "cpu.window-rounds" to 1))
        sampler.reconfigure()
        assertTrue(tasks.first().cancelled)
        assertEquals(60L, tasks.last().period)
        assertTrue(sampler.snapshot(10).isEmpty())
        ManagedConfigStore.replace(mapOf("debug" to true, "cpu.enabled" to false))
        sampler.reconfigure()
        assertFalse(sampler.isSampling())
        assertTrue(tasks.last().cancelled)
        tasks.forEach { it.run() }
        assertEquals(1, calls)
        sampler.stop()
        ManagedConfigStore.replace(mapOf("debug" to true, "cpu.enabled" to true))
        sampler.reconfigure()
        assertEquals(2, tasks.size)
    }

    @Test
    fun `采样中重载不允许并发采样或旧窗口结果回流`() {
        config["debug"] = true
        sampler.registry.register("TestPlugin", loader)
        sampler.start()
        var calls = 0
        sampler.threadBeanProvider = {
            calls++
            if (calls == 1) {
                config["debug"] = false
                sampler.reconfigure()
                config["debug"] = true
                sampler.reconfigure()
                tasks.last().run()
            }
            ManagementFactory.getThreadMXBean()
        }
        tasks.first().run()
        assertEquals(1, calls)
        assertTrue(tasks.first().cancelled)
        assertTrue(sampler.snapshot(10).isEmpty())
        tasks.last().run()
        assertEquals(2, calls)
        assertTrue(sampler.snapshot(10).isNotEmpty())
        config["debug"] = false
        sampler.reconfigure()
        assertFalse(sampler.isSampling())
        assertTrue(sampler.snapshot(10).isEmpty())
    }

    @Test
    fun `空注册表不采栈 有插件时批量限深并跳过已退出线程`() {
        config["debug"] = true
        val calls = mutableListOf<String>()
        val current = Thread.currentThread().id
        val ids = longArrayOf(Long.MAX_VALUE, current)
        val bean = Proxy.newProxyInstance(
            ThreadMXBean::class.java.classLoader,
            arrayOf(ThreadMXBean::class.java),
        ) { _, method, args ->
            calls.add(method.name)
            when (method.name) {
                "getAllThreadIds" -> ids
                "getThreadInfo" -> {
                    val arguments = requireNotNull(args)
                    assertTrue(ids.contentEquals(arguments[0] as LongArray))
                    assertEquals(40, arguments[1])
                    arrayOf<ThreadInfo?>(null, ManagementFactory.getThreadMXBean().getThreadInfo(current, 40))
                }
                else -> error("意外的线程管理调用 ${method.name}")
            }
        } as ThreadMXBean
        sampler.threadBeanProvider = { bean }
        sampler.start()
        val task = tasks.single()
        task.run()
        assertFalse(sampler.sampleOnce())
        assertTrue(calls.isEmpty())
        sampler.registry.register("TestPlugin", loader)
        task.run()
        assertEquals("TestPlugin", sampler.snapshot(10).single().plugin)
        sampler.registry.unregister("TestPlugin")
        task.run()
        assertEquals(listOf("getAllThreadIds", "getThreadInfo"), calls)
    }

    @Test
    fun `窗口淘汰后各插件占比之和仍为 100`() {
        config["debug"] = true
        sampler.registry.register("TestPlugin", loader)
        sampler.start()
        val task = tasks.single()
        repeat(4) { task.run() }
        val sum = sampler.snapshot(10).sumOf { it.percent }
        assertEquals(100.0, sum, 0.5, "窗口内各插件样本占比之和应为 100")
        sampler.registry.unregister("TestPlugin")
        sampler.registry.register("OtherPlugin", loader)
        repeat(2) { task.run() }
        assertEquals("OtherPlugin", sampler.snapshot(10).single().plugin)
    }
}
