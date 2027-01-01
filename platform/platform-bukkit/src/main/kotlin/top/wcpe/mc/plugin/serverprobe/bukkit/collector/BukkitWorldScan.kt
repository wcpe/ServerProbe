package top.wcpe.mc.plugin.serverprobe.bukkit.collector

import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.api.model.metrics.WorldMetrics
import java.util.function.LongSupplier

/**
 * 一轮 Bukkit 世界采集，只在主线程推进。所有世界共用每 tick 的区块额度和软时间预算。
 * 区块列表按世界惰性取得，完成一个世界就释放其数组，实体列表不跨 tick 保留。
 */
internal class BukkitWorldScan(
    initial: List<World>,
    val withTypes: Boolean,
    val chunksPerTick: Int,
    private val counter: TileEntityCounter,
    private val clock: LongSupplier,
) {
    private var worlds = initial.toList()
    private val completed = ArrayList<WorldMetrics>(initial.size)
    private var cursor: TileEntityCounter.Cursor? = null
    private var started = 0L
    private val expired = { clock.asLong - started >= SLICE_NANOS }

    /** 续采前核对世界身份，避免使用已卸载或同名重建的世界。 */
    fun advance(current: List<World>): List<WorldMetrics>? {
        if (worlds.size != current.size || worlds.indices.any { worlds[it] !== current[it] }) {
            cursor = null
            completed.clear()
            worlds = current.toList()
        }
        started = clock.asLong
        var remaining = chunksPerTick
        while (completed.size < worlds.size) {
            val world = worlds[completed.size]
            val batch = cursor ?: counter.Cursor(world.loadedChunks).also { cursor = it }
            remaining -= batch.advance(remaining, expired)
            // 获取空区块列表也可能耗尽预算，此时把实体列表留到下一拍。
            if (!batch.complete || expired()) return null
            completed += snapshot(world, batch)
            cursor = null
            if (completed.size < worlds.size && (remaining == 0 || expired())) return null
        }
        return completed
    }

    /** 世界接口本身不能中断，一次枚举可能超过预算。按类型分组只在调试模式启用。 */
    private fun snapshot(world: World, batch: TileEntityCounter.Cursor): WorldMetrics {
        val entities = world.entities
        return WorldMetrics.builder()
            .name(world.name)
            .loadedChunks(batch.scanned)
            .entityCount(entities.size)
            .tileEntityCount(batch.count)
            .entitiesByType(if (withTypes) entities.groupingBy { it.type.name }.eachCount() else null)
            .build()
    }

    private companion object {
        const val SLICE_NANOS = 1_000_000L
    }
}
