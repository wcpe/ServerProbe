package top.wcpe.mc.plugin.serverprobe.e2e

import org.bukkit.World
import org.bukkit.plugin.Plugin
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 每个中心按行遍历，不保留区块或大批异步任务。坐标以区块为单位。 */
internal data class TerrainArea(val world: String, val x: Int, val z: Int, val radius: Int) {
    val size: Int get() = (radius * 2 + 1) * (radius * 2 + 1)

    fun at(index: Int): Pair<Int, Int> {
        require(index in 0 until size)
        val width = radius * 2 + 1
        return (x - radius + index % width) to (z - radius + index / width)
    }
}

/**
 * 仅供独立的地图准备场景使用。全局任务每拍补充少量请求，完成回调只碰原子计数器。
 * 不在 tick 线程等待异步结果，不强制常驻区块。正式测量另起实例读取已保存的地图。
 */
internal class TerrainPreparation(
    private val plugin: Plugin,
    private val folia: Boolean,
    private val later: (Long, () -> Unit) -> Unit,
    private val results: ScenarioResultWriter,
    private val pass: (String, Map<String, String>) -> Unit,
    private val fail: (String) -> Unit,
) {
    private val pending = AtomicInteger()
    private val finished = AtomicInteger()
    private val error = AtomicReference<String?>()
    private val areas = mutableListOf<TerrainArea>()
    private var areaIndex = 0
    private var offset = 0

    fun start() = checked {
        val expected = if (folia) listOf("world", "world_nether", "world_the_end") else listOf("world")
        for (name in expected) {
            val world = checkNotNull(plugin.server.getWorld(name)) { "未加载测试世界 $name" }
            val spawn = world.spawnLocation
            val radius = if (folia) REGION_RADIUS else ROAM_RADIUS
            areas.add(TerrainArea(name, spawn.blockX shr 4, spawn.blockZ shr 4, radius))
            // 区域验收固定传送到原点，不能假设出生点一定在那里。
            if (folia && (areas.last().x != 0 || areas.last().z != 0)) {
                areas.add(TerrainArea(name, 0, 0, REGION_RADIUS))
            }
        }
        step()
    }

    private fun step(): Unit = checked {
        error.get()?.let { return@checked fail(it) }
        val capacity = (MAX_IN_FLIGHT - pending.get()).coerceAtLeast(0)
        repeat(capacity) {
            val area = areas.getOrNull(areaIndex) ?: return@repeat
            val world = checkNotNull(plugin.server.getWorld(area.world))
            val (x, z) = area.at(offset++)
            if (offset == area.size) {
                offset = 0
                areaIndex++
            }
            pending.incrementAndGet()
            if (folia) {
                plugin.server.regionScheduler.execute(plugin, world, x, z) { request(world, x, z) }
            } else {
                request(world, x, z)
            }
        }
        if (areaIndex == areas.size && pending.get() == 0) {
            finish()
        } else {
            later(1, ::step)
        }
    }

    private fun request(world: World, x: Int, z: Int) {
        try {
            world.getChunkAtAsync(x, z, true, false).whenComplete { chunk, cause ->
                if (cause == null && chunk != null) finished.incrementAndGet()
                else error.compareAndSet(null, "区块 ($x, $z) 生成失败")
                pending.decrementAndGet()
            }
        } catch (exception: RuntimeException) {
            error.compareAndSet(null, "提交区块 ($x, $z) 失败：${exception.javaClass.simpleName}")
            pending.decrementAndGet()
        }
    }

    private fun finish() {
        val expected = areas.sumOf { it.size }
        val done = finished.get()
        results.assertTrue("terrain.complete", expected > 0 && expected == done && error.get() == null)
        val records = areas.mapIndexed { i, area ->
            "area.$i" to "${area.world},${area.x},${area.z},${area.radius}"
        }.toMap()
        pass("测试地图异步生成完成", records + ("chunks" to done.toString()))
    }

    private inline fun checked(operation: () -> Unit) {
        try {
            operation()
        } catch (exception: Exception) {
            fail("预生成失败：${exception.javaClass.simpleName}")
        }
    }

    private companion object {
        const val MAX_IN_FLIGHT = 4
        const val REGION_RADIUS = 12
        const val ROAM_RADIUS = 28
    }
}
