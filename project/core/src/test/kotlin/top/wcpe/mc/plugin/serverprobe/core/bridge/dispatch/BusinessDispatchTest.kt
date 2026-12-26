package top.wcpe.mc.plugin.serverprobe.core.bridge.dispatch

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionRequest
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionResult
import top.wcpe.mc.plugin.serverprobe.api.bridge.BusinessProvider
import top.wcpe.mc.plugin.serverprobe.api.bridge.DomainManifest
import top.wcpe.mc.plugin.serverprobe.api.bridge.Principal
import top.wcpe.mc.plugin.serverprobe.core.bridge.BusinessHostImpl
import top.wcpe.mc.plugin.serverprobe.core.bridge.ProviderHealthRegistry
import top.wcpe.mc.plugin.serverprobe.core.bridge.TestManifests
import top.wcpe.mc.plugin.serverprobe.core.config.HealthSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 用闸门固定采样点，不靠休眠推测线程数或执行顺序。 */
class BusinessDispatchTest {
    private val host = BusinessHostImpl().apply {
        healthRegistry = ProviderHealthRegistry().apply { settingsProvider = { HealthSettings() } }
    }
    private val release = CountDownLatch(1)
    private val interrupted = CountDownLatch(1)
    private val calls = AtomicInteger()
    private val request = ActionRequest("demo", "ping", "{}", "", Principal.unknown())

    // 只统计本宿主，避免其他测试遗留的同名空闲线程影响结果。
    private val workers = BusinessHostImpl::class.java.getDeclaredField("executor").apply {
        isAccessible = true
    }.get(host) as ThreadPoolExecutor

    private fun register(count: Int): CountDownLatch {
        val entered = CountDownLatch(count)
        host.register(object : BusinessProvider {
            override fun domain(): String = request.domain
            override fun manifest(): DomainManifest = TestManifests.withActions(domain(), "ping")
            override fun dispatch(request: ActionRequest): ActionResult {
                calls.incrementAndGet()
                entered.countDown()
                try {
                    check(release.await(5, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    // 模拟收到中断后仍返回成功的第三方插件，迟到的成功不能覆盖已确定的结果。
                }
                return ActionResult.ok(request.requestId)
            }
        })
        return entered
    }

    @AfterEach
    fun close() {
        release.countDown()
        host.shutdown()
        assertTrue(workers.awaitTermination(2, TimeUnit.SECONDS))
    }

    @Test
    fun `两个异步请求只占两个业务线程且各记账一次`() {
        val entered = register(2)
        val pending = List(2) { host.dispatchAsync(request) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals(2, workers.activeCount, "不能再占用同池线程等待业务结果")
        release.countDown()
        val results = pending.map { it.get(2, TimeUnit.SECONDS) }
        assertTrue(results.all { it.success && it.outputJson.isNotEmpty() })
        assertEquals(2L, host.healthOf(request.domain).dispatchCount)
    }

    @Test
    fun `业务位满时同步异步都明确拒绝且不调用插件`() {
        val entered = register(LIMIT)
        val pending = List(LIMIT) { host.dispatchAsync(request) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val overflow = host.dispatchAsync(request)
        assertTrue(overflow.isDone, "满载请求必须立即失败而非排队")
        assertEquals("BUSINESS_BUSY", overflow.get().errorCode)
        assertEquals("BUSINESS_BUSY", host.dispatch(request).errorCode)
        assertEquals(LIMIT, calls.get())
        assertEquals(2L, host.healthOf(request.domain).failureCount)
        release.countDown()
        assertTrue(pending.all { it.get(2, TimeUnit.SECONDS).success })
        assertEquals(LIMIT + 2L, host.healthOf(request.domain).dispatchCount)
    }

    @Test
    fun `业务位已满时异步任务中的同步重入仍内联执行`() {
        val entered = register(LIMIT - 1)
        val pending = List(LIMIT - 1) { host.dispatchAsync(request) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        host.register(object : BusinessProvider {
            override fun domain(): String = "nested"
            override fun manifest(): DomainManifest = TestManifests.withActions(domain(), "outer", "inner")
            override fun dispatch(request: ActionRequest): ActionResult = if (request.action == "inner") {
                ActionResult.ok()
            } else {
                host.dispatch(ActionRequest(domain(), "inner", "{}", "", Principal.unknown()))
            }
        })
        val outer = ActionRequest("nested", "outer", "{}", "", Principal.unknown())
        assertTrue(host.dispatchAsync(outer).get(2, TimeUnit.SECONDS).success)
        assertEquals(2L, host.healthOf("nested").dispatchCount)
        release.countDown()
        assertTrue(pending.all { it.get(2, TimeUnit.SECONDS).success })
    }

    @Test
    fun `异步超时以失败结果完成并中断实际任务`() {
        host.dispatchTimeoutMs = 500
        val entered = register(1)
        val pending = host.dispatchAsync(request)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val result = pending.get(2, TimeUnit.SECONDS)
        assertFalse(result.success)
        assertTrue(result.errorMessage.contains("超时"))
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertEquals(1L, host.healthOf(request.domain).failureCount)
        assertEquals(1L, host.healthOf(request.domain).dispatchCount)
    }

    @Test
    fun `取消异步请求会中断实际任务且不重复记账`() {
        val entered = register(1)
        val pending = host.dispatchAsync(request)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(pending.cancel(true))
        assertTrue(pending.isCancelled)
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertEquals(1L, host.healthOf(request.domain).failureCount)
        assertEquals(1L, host.healthOf(request.domain).dispatchCount)
    }

    @Test
    fun `首个超时回调阻塞时后续请求仍能按时收到失败结果`() {
        host.dispatchTimeoutMs = 500
        val entered = register(2)
        val callback = CountDownLatch(1)
        val first = host.dispatchAsync(request)
        val notified = first.thenRun {
            callback.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        assertTrue(callback.await(2, TimeUnit.SECONDS))
        val second = host.dispatchAsync(request)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(second.get(2, TimeUnit.SECONDS).errorMessage.contains("超时"))
        release.countDown()
        notified.get(2, TimeUnit.SECONDS)
    }

    @Test
    fun `取消等待但不要求中断时实际任务仍受原超时保护`() {
        host.dispatchTimeoutMs = 500
        val entered = register(1)
        val pending = host.dispatchAsync(request)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(pending.cancel(false))
        assertTrue(interrupted.await(2, TimeUnit.SECONDS), "不能因取消等待导致原始超时保护被移除")
        assertTrue(pending.isCancelled)
    }

    @Test
    fun `关闭使在途请求结束且关闭后的新请求也以失败结果完成`() {
        val entered = register(1)
        val pending = host.dispatchAsync(request)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        host.shutdown()
        assertFalse(pending.get(2, TimeUnit.SECONDS).success)
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertFalse(host.dispatchAsync(request).get(2, TimeUnit.SECONDS).success)
        assertFalse(host.dispatch(request).success)
    }

    private companion object {
        const val LIMIT = 8
    }
}
