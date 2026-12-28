package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import taboolib.module.configuration.Configuration
import top.wcpe.mc.plugin.serverprobe.core.config.BridgeConfigSource
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfigBridgeConfigSource
import top.wcpe.mc.plugin.serverprobe.core.control.BridgeTarget
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneIdentity
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneModeService
import top.wcpe.mc.plugin.serverprobe.core.control.ControlPlaneRuntime
import top.wcpe.mc.plugin.serverprobe.core.control.LocalListenerGate
import top.wcpe.mc.plugin.serverprobe.core.control.ProbeMode
import top.wcpe.mc.plugin.serverprobe.core.testsupport.DelayedModeDecision
import top.wcpe.mc.plugin.serverprobe.core.testsupport.testConfiguration
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 桥客户端启动期的行为契约。
 *
 * 1. **启用线程不阻塞**：`@PostEnable` 跑在主线程，旧实现里 `doStart()` 会同步等模式判定（上限 5s），
 *    失败回滚再叠 4s —— 直接违反“主线程禁止阻塞 IO/长等待”的红线。
 * 2. **托管目标能自愈**：旧实现只算一次，判定超时拿到 null 就“定论”下去；托管部署里 `bridge.*`
 *    已被自动迁移清空，于是整场会话不连控制面且无重试入口。
 */
class BridgeClientStartupTest {

    private val initialCapabilities = BridgeCapabilities.snapshot()

    @BeforeEach
    fun setUp() {
        ProbeConfig.conf = testConfiguration(mapOf("bridge.enabled" to false))
        ControlPlaneRuntime.reset()
        LocalListenerGate.clearBoundForTest()
    }

    @AfterEach
    fun tearDown() {
        (BridgeCapabilities.snapshot() - initialCapabilities).forEach(BridgeCapabilities::removeCapability)
        ProbeConfig.conf = testConfiguration()
        ControlPlaneRuntime.reset()
        LocalListenerGate.clearBoundForTest()
    }

    /** 引导阶段还在读取配置时，调用 start 的线程已返回。 */
    @Test
    fun `start 不在启用线程上执行引导装配`() {
        val client = BridgeClient()
        val bootstrap = CompletableFuture<Thread>()
        val release = CountDownLatch(1)
        client.configSource = object : BridgeConfigSource by ProbeConfigBridgeConfigSource {
            override fun enabled(): Boolean {
                bootstrap.complete(Thread.currentThread())
                check(release.await(5, TimeUnit.SECONDS))
                return false
            }
        }
        try {
            client.start()
            val worker = bootstrap.get(5, TimeUnit.SECONDS)
            assertNotSame(Thread.currentThread(), worker)
            assertTrue(worker.isAlive)
            // 本用例验证启用线程不会阻塞，让测试用的配置读取正常返回后再停机。
            release.countDown()
            worker.join(STOP_SETTLE_MS)
            assertFalse(worker.isAlive)
        } finally {
            release.countDown()
            client.stop()
        }
    }

    /** 首次等待超时后才发布身份，必须无需第二次 start 就能向托管地址发送首帧。 */
    @ParameterizedTest
    @CsvSource("false, '', ''", "true, '', local", "true, ws://127.0.0.1:9/ws, ''")
    fun `本地桥关闭或配置不全时仍能等到托管身份`(enabled: Boolean, url: String, token: String) {
        verifyConnection { client, endpoint ->
            configureLocalBridge(enabled, url, token)
            val ready = CountDownLatch(1)
            val decision = DelayedModeDecision { timeoutMs -> ready.await(timeoutMs, TimeUnit.MILLISECONDS) }
            client.modeReadiness = decision::awaitReady
            client.start()
            assertTrue(decision.awaitRetry().isAlive)
            assertNull(client.senderStatus(), "判定未完成时不能提前创建发送器")
            val identity = ControlPlaneIdentity(1, "fixture", endpoint, "managed", "opaque", emptyList(), "")
            ControlPlaneRuntime.publish(ProbeMode.MANAGED, identity)
            ready.countDown()
        }
    }

    /** 两个目标均可用时，首轮超时不能让托管能力落在本地残留的连接上。 */
    @Test
    fun `判定晚到且本地配置完整时只连接托管目标`() {
        ServerSocketChannel.open().use { legacy ->
            legacy.socket().bind(InetSocketAddress("127.0.0.1", 0))
            legacy.configureBlocking(false)
            verifyConnection { client, endpoint ->
                configureLocalBridge(true, "ws://127.0.0.1:${legacy.socket().localPort}/ws", "local")
                val ready = CountDownLatch(1)
                val decision = DelayedModeDecision { ready.await(it, TimeUnit.MILLISECONDS) }
                client.modeReadiness = decision::awaitReady
                client.start()
                decision.awaitRetry()
                assertNull(client.senderStatus())
                val identity = ControlPlaneIdentity(1, "fixture", endpoint, "managed", "opaque", emptyList(), "")
                ControlPlaneRuntime.publish(ProbeMode.MANAGED, identity)
                ready.countDown()
            }
            legacy.accept().use { assertNull(it, "不能连接本地残留的地址") }
        }
    }

    /** 立即或延迟确认为独立模式后，配置完整的独立桥都能正常连接。 */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `判定独立模式后使用本地配置`(immediate: Boolean) {
        verifyConnection { client, endpoint ->
            configureLocalBridge(true, endpoint, "local")
            val decision = DelayedModeDecision { true }
            client.modeReadiness = { immediate || decision.awaitReady(it) }
            client.start()
        }
    }

    /** 托管握手不能在配置就绪后再次清空共享视图，独立模式仍需重读本地凭证。 */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `桥只在独立模式下重读本地连接配置`(managed: Boolean) {
        val reloads = AtomicInteger()
        verifyConnection { client, endpoint ->
            configureLocalBridge(!managed, endpoint, "local")
            ProbeConfig.conf = object : Configuration by ProbeConfig.conf {
                override fun reload() {
                    reloads.incrementAndGet()
                }
            }
            assertTrue(ProbeConfig.awaitLoaded())
            assertEquals(1, reloads.get())
            if (managed) {
                val identity = ControlPlaneIdentity(1, "fixture", endpoint, "managed", "opaque", emptyList(), "")
                ControlPlaneRuntime.publish(ProbeMode.MANAGED, identity)
            }
            client.modeReadiness = { true }
            client.start()
        }
        assertEquals(if (managed) 1 else 2, reloads.get())
    }

    /** 模式明确后不应继续重试本地关闭的桥。 */
    @Test
    fun `超时后确认为独立模式且本地桥关闭时结束引导`() {
        val client = BridgeClient()
        val decision = DelayedModeDecision { true }
        client.modeReadiness = decision::awaitReady
        try {
            client.start()
            val worker = decision.awaitRetry()
            worker.join(STOP_SETTLE_MS)
            assertFalse(worker.isAlive)
            assertNull(client.senderStatus())
        } finally {
            client.stop()
        }
    }

    /** 第二次等待走真实的判定服务，停机必须在模式未决时直接唤醒并回收引导线程。 */
    @Test
    fun `停机取消超时后的模式等待`() {
        val client = BridgeClient()
        client.modeService = ControlPlaneModeService()
        val decision = DelayedModeDecision(client.modeService::awaitReady)
        client.modeReadiness = decision::awaitReady
        val worker = try {
            client.start()
            decision.awaitRetry()
        } finally {
            client.stop()
        }
        assertFalse(worker.isAlive)
        assertNull(client.senderStatus())
    }

    /** 使用真实配置读取路径，禁用磁盘队列并固定实例标识。 */
    private fun configureLocalBridge(enabled: Boolean, url: String, token: String) {
        ProbeConfig.conf = testConfiguration(
            mapOf(
                "bridge.enabled" to enabled,
                "bridge.url" to url,
                "bridge.token" to token,
                "bridge.instance" to "standalone",
                "bridge.line.spill-enabled" to false,
            ),
        )
    }

    /** 仅在回环地址上完成握手，收到首个文本帧后先停桥再关对端，避免进入重连退避。 */
    private fun verifyConnection(start: (BridgeClient, String) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val client = BridgeClient()
            client.commandRegistry = BridgeCommandRegistry()
            client.modeService = ControlPlaneModeService()
            var peer: Socket? = null
            try {
                start(client, "ws://127.0.0.1:${server.localPort}/ws")
                peer = server.accept()
                peer.soTimeout = 5_000
                peer.respondToHandshake("101 Switching Protocols")
                assertEquals(0x81, peer.getInputStream().read(), "桥应在握手后发出首帧")
            } finally {
                client.stop()
                peer?.close()
            }
        }
    }

    /** 判定晚于启动落地时，后续取目标必须能补上（而不是把 null 定论到底）。 */
    @Test
    fun `托管目标晚到时能自愈`() {
        val client = BridgeClient()
        client.managedTargetProvider = { null }
        assertNull(client.currentManagedTarget(), "判定未落地时不得凭空造出托管目标")

        val target = BridgeTarget("ws://127.0.0.1:9/ws", "opaque-credential", "instance-heal", "e2e")
        client.managedTargetProvider = { target }

        assertEquals("instance-heal", client.currentManagedTarget()?.instanceId, "判定落地后应能补取到目标")
        assertEquals(
            "ws://127.0.0.1:9/ws",
            client.currentManagedTarget()?.endpoint,
            "补取到的目标应被缓存且保持稳定",
        )
    }

    /**
     * 停机先到：`stop()` 不得因“running 还没置 true”就早早退场。
     *
     * 装配已下移到引导线程，旧实现在“启用后立刻停机”时会让 stop 直接返回，而引导线程醒来后
     * 照样建池起线程——停机之后仍有四条线程在跑，序号落盘/落盘 flush 全被跳过。
     */
    @Test
    fun `停机先到时不残留桥线程`() {
        val client = BridgeClient()

        client.start()
        client.stop()

        // stop 已等待引导线程退出。对仍在收尾的工作线程直接等待终止信号。
        val remaining = Thread.getAllStackTraces().keys.filter { it.name.startsWith(BRIDGE_THREAD_PREFIX) }
        for (worker in remaining) {
            worker.join(STOP_SETTLE_MS)
            assertFalse(worker.isAlive, "停机后仍在运行的桥线程 ${worker.name}")
        }
    }

    private companion object {
        /** 等引导线程收手的上限（毫秒）。 */
        private const val STOP_SETTLE_MS = 2_000L

        /** 桥线程名前缀（引导线程与工作线程共用）。 */
        private const val BRIDGE_THREAD_PREFIX = "ServerProbe-Bridge"
    }
}
