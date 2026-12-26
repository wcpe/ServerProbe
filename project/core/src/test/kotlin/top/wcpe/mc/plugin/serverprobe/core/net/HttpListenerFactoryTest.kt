package top.wcpe.mc.plugin.serverprobe.core.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class HttpListenerFactoryTest {
    @Test
    fun `停止监听时同时关闭其工作线程池`() {
        val pool = httpWorkers("测试监听")
        val listener = JdkHttpListenerFactory { pool }.bind(InetSocketAddress("127.0.0.1", 0), 8) {}
        try {
            assertTrue(pool.submit<Boolean> { Thread.currentThread().isDaemon }.get(3, TimeUnit.SECONDS))
        } finally {
            listener.stop()
        }
        assertTrue(pool.isShutdown)
        assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
    }

    @Test
    fun `监听池限定四个工作线程和八个排队请求且过载连接及时断开`() {
        val pool = httpWorkers("测试监听")
        var port = 0
        val listener = JdkHttpListenerFactory { pool }.bind(InetSocketAddress("127.0.0.1", 0), 8) {
            port = it.address.port
        }
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        try {
            repeat(12) {
                pool.submit {
                    started.countDown()
                    release.await(8, TimeUnit.SECONDS)
                }
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertEquals(4, pool.poolSize)
            assertEquals(8, pool.queue.size)
            assertThrows<RejectedExecutionException> { pool.execute { error("不得退回提交线程") } }
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                val first = try {
                    socket.getInputStream().read()
                } catch (_: SocketException) {
                    // 不同系统上连接重置和正常断开都可能出现。
                    -1
                }
                assertEquals(-1, first)
            }
        } finally {
            release.countDown()
            listener.stop()
        }
        assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
    }
}
