package top.wcpe.mc.plugin.serverprobe.bungee.collector

import net.md_5.bungee.api.Callback
import net.md_5.bungee.api.ServerPing
import net.md_5.bungee.api.config.ServerInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/** BungeeCord 回调式子服 ping 兼容测试。 */
class BungeeServerPingInvokerTest {

    /** 仅提供 Callback 重载的 ServerInfo 也必须判定为可达。 */
    @Test
    fun `回调式 ping 成功时记录可达状态`() {
        val serverInfo = serverInfo { callback -> callback.done(ServerPing(), null) }

        val cache = BungeeServerPingInvoker()
        cache.ping("a", serverInfo)
        val result = requireNotNull(cache["a"])

        assertTrue(result.reachable, "回调成功时子服必须标记为可达")
        assertTrue(result.pingMs >= 0, "回调成功时必须记录非负 RTT")
    }

    /** Callback 返回异常时必须保持不可达降级语义。 */
    @Test
    fun `回调式 ping 失败时保持不可达状态`() {
        val serverInfo = serverInfo { callback -> callback.done(null, IllegalStateException("连接失败")) }

        val cache = BungeeServerPingInvoker()
        cache.ping("a", serverInfo)
        val result = requireNotNull(cache["a"])

        assertEquals(false, result.reachable, "回调失败时子服必须标记为不可达")
        assertEquals(-1, result.pingMs, "回调失败时 RTT 必须为 -1")
    }

    @Test
    fun `慢后端不拖累其他后端且超时后迟到回调不能覆盖新结果`() {
        var now = 0L
        val cache = BungeeServerPingInvoker { now }
        val calls = mutableListOf<Callback<ServerPing>>()
        val slow = serverInfo { calls.add(it) }
        cache.ping("a", slow)
        cache.ping("a", slow)
        cache.ping("b", serverInfo { it.done(ServerPing(), null) })
        assertEquals(1, calls.size)
        assertTrue(requireNotNull(cache["b"]).reachable)
        assertNull(cache["a"])
        now = TimeUnit.SECONDS.toNanos(3)
        assertEquals(BungeePingResult(-1, false), cache["a"])
        cache.ping("a", slow)
        assertEquals(2, calls.size)
        now += TimeUnit.MILLISECONDS.toNanos(20)
        calls[1].done(ServerPing(), null)
        calls[0].done(null, IllegalStateException())
        assertEquals(BungeePingResult(20, true), cache["a"])
    }

    @Test
    fun `等待期间保留缓存且关闭后拒绝回调和新请求`() {
        var now = 0L
        val cache = BungeeServerPingInvoker { now }
        val calls = mutableListOf<Callback<ServerPing>>()
        val server = serverInfo { calls.add(it) }
        cache.ping("a", server)
        calls[0].done(ServerPing(), null)
        cache.ping("a", server)
        assertTrue(requireNotNull(cache["a"]).reachable)
        now = TimeUnit.SECONDS.toNanos(3)
        calls[1].done(ServerPing(), null)
        assertEquals(BungeePingResult(-1, false), cache["a"])
        cache.ping("a", server)
        cache.shutdown()
        calls[2].done(ServerPing(), null)
        cache.ping("a", server)
        assertEquals(3, calls.size)
        assertNull(cache["a"])
    }

    private fun serverInfo(onPing: (Callback<ServerPing>) -> Unit): ServerInfo {
        return Proxy.newProxyInstance(
            ServerInfo::class.java.classLoader,
            arrayOf(ServerInfo::class.java)
        ) { _, method, args ->
            if (method.name == "ping") {
                @Suppress("UNCHECKED_CAST")
                onPing(args[0] as Callback<ServerPing>)
            }
            null
        } as ServerInfo
    }
}
