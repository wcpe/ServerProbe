package top.wcpe.mc.plugin.serverprobe.bukkit.mcp

import top.wcpe.mc.plugin.serverprobe.core.mcp.PlayerLookupResult
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局调度器逐 tick 投递，实体回调只交付自己的结果。锁内只维护有界内存状态，
 * 不调平台、不读玩家、不等待 future。T 是玩家会话，以对象身份区分同 UUID 重连。
 */
internal class PlayerDiagnosticsRefresh<T : Any>(
    private val nextTick: (() -> Unit) -> Unit,
    private val owned: (T, () -> PlayerLookupResult?) -> CompletableFuture<PlayerLookupResult?>,
    private val read: (T) -> PlayerLookupResult?,
) {
    @Volatile
    var cache = ConcurrentHashMap<String, PlayerLookupResult>()
        private set

    @Volatile
    private var current: Any? = null
    private var staged = ConcurrentHashMap<String, PlayerLookupResult>()
    private val pending = IdentityHashMap<T, Any>()
    private var stopped = false

    fun refresh(players: Collection<T>) {
        val round = synchronized(this) {
            if (stopped) return
            staged = ConcurrentHashMap()
            Any().also { current = it }
        }
        val sampled = players.take(PLAYER_LIMIT).iterator()
        fun step(tick: Int) {
            if (current !== round) return
            repeat(BATCH_SIZE) {
                if (sampled.hasNext()) dispatch(round, sampled.next())
            }
            if (tick >= TIMEOUT_TICKS || (!sampled.hasNext() && synchronized(this) { !pending.containsValue(round) })) {
                publish(round)
            } else {
                runCatching { nextTick { step(tick + 1) } }.onFailure { publish(round) }
            }
        }
        step(0)
    }

    private fun dispatch(round: Any, player: T) {
        synchronized(this) {
            // 超时只结束本轮发布。旧任务真正结束前不重复投递，即使 region 长期停顿也有总上限。
            if (current !== round || pending.size >= PLAYER_LIMIT || pending.containsKey(player)) return
            pending[player] = round
        }
        runCatching {
            owned(player) { if (current === round) read(player) else null }
                .whenComplete { result, _ -> complete(round, player, result) }
        }.onFailure { complete(round, player, null) }
    }

    @Synchronized
    private fun complete(round: Any, player: T, result: PlayerLookupResult?) {
        if (!pending.remove(player, round)) return
        if (current === round && result != null) staged[result.name.lowercase()] = result
    }

    @Synchronized
    private fun publish(round: Any) {
        if (current !== round) return
        cache = staged
        current = null
    }

    @Synchronized
    fun quit(player: T, name: String) {
        pending.remove(player)
        val key = name.lowercase()
        staged.remove(key)
        cache.remove(key)
    }

    @Synchronized
    fun stop() {
        stopped = true
        current = null
        pending.clear()
        cache.clear()
        staged.clear()
    }

    companion object {
        const val PLAYER_LIMIT = 200
        private const val BATCH_SIZE = 5
        private const val TIMEOUT_TICKS = 80
    }
}
