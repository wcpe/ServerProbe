package top.wcpe.mc.plugin.serverprobe.bukkit.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlayerLookupResult
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture

class PlayerDiagnosticsRefreshTest {
    private val ticks = ArrayDeque<() -> Unit>()

    @Test
    fun `主线程直执也每次只采五名且整轮最多两百名`() {
        var reads = 0
        val sampler = PlayerDiagnosticsRefresh<String>(
            nextTick = ticks::addLast,
            owned = { _, read -> CompletableFuture.completedFuture(read()) },
            read = { reads++; result(it) },
        )
        sampler.refresh(List(250) { "p$it" })
        assertEquals(5, reads)
        assertTrue(sampler.cache.isEmpty())
        repeat(39) { ticks.removeFirst()() }
        assertTrue(ticks.isEmpty())
        assertEquals(200, reads)
        assertEquals(200, sampler.cache.size)
    }

    @Test
    fun `实体退役、调度失败、退服不会阻止本轮其他玩家发布`() {
        val retired = CompletableFuture<PlayerLookupResult?>()
        val disconnected = CompletableFuture<PlayerLookupResult?>()
        val sampler = PlayerDiagnosticsRefresh<String>(
            nextTick = ticks::addLast,
            owned = { name, read ->
                when (name) {
                    "retired" -> retired
                    "quit" -> disconnected
                    "rejected" -> error("disabled")
                    else -> CompletableFuture.completedFuture(read())
                }
            },
            read = ::result,
        )
        sampler.refresh(listOf("retired", "quit", "rejected", "ok"))
        sampler.quit("quit", "quit")
        disconnected.complete(result("quit"))
        retired.completeExceptionally(IllegalStateException("retired"))
        ticks.removeFirst()()
        assertEquals(setOf("ok"), sampler.cache.keys)
        sampler.quit("ok", "ok")
        assertTrue(sampler.cache.isEmpty())
    }

    @Test
    fun `卡住的实体跨轮不重复排队且过期或停机后的回调不再读取玩家`() {
        val callbacks = ArrayDeque<() -> Unit>()
        val reads = mutableListOf<String>()
        val sampler = PlayerDiagnosticsRefresh<String>(
            nextTick = ticks::addLast,
            owned = { _, read ->
                CompletableFuture<PlayerLookupResult?>().also { future -> callbacks.addLast { future.complete(read()) } }
            },
            read = { reads.add(it); result(it) },
        )
        sampler.refresh(listOf("stalled"))
        repeat(80) { ticks.removeFirst()() }
        assertTrue(ticks.isEmpty())
        sampler.refresh(listOf("stalled", "old"))
        sampler.refresh(listOf("fresh"))
        assertEquals(3, callbacks.size)
        repeat(3) { callbacks.removeFirst()() }
        repeat(2) { ticks.removeFirst()() }
        assertEquals(setOf("fresh"), sampler.cache.keys)
        sampler.refresh(listOf("later"))
        sampler.stop()
        callbacks.removeFirst()()
        ticks.removeFirst()()
        assertEquals(listOf("fresh"), reads)
        assertTrue(sampler.cache.isEmpty())
        assertTrue(ticks.isEmpty())
    }

    private fun result(name: String) = PlayerLookupResult(name, name, online = true)
}
