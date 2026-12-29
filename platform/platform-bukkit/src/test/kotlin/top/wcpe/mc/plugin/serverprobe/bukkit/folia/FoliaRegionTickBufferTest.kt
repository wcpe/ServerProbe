package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionTickBuffer.RegionTickInput
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionTickBuffer.TickValues

/**
 * [FoliaRegionTickBuffer] 的纯逻辑单元测试。
 *
 * 覆盖：含玩家才纳入、TPS/MSPT 分位段映射、中心坐标变化产生新序列、
 * 无玩家自然过期、region 消失的 retainAlive 清理、按世界加权汇总。
 */
class FoliaRegionTickBufferTest {

    @Test
    fun `含玩家的 region 纳入并映射 TickData 分位段`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 2), 1_000L)

        val metrics = buffer.snapshot(1_000L).regions.single()
        assertEquals(11L, metrics.foliaRegionId)
        assertTrue(metrics.isObserved)
        assertEquals(2, metrics.playerCount)
        // TPS/MSPT 直接取 TickData 分位段均值
        assertEquals(20.0, metrics.tpsAvg)
        assertEquals(19.5, metrics.tpsP95)   // 最差 5%
        assertEquals(19.0, metrics.tpsP99)   // 最差 1%
        assertEquals(25.0, metrics.msptAvg)
        assertEquals(30.0, metrics.msptP95)
        assertEquals(35.0, metrics.msptP99)
        assertEquals(1200L, metrics.sampleCount)  // collectedTicks
    }

    @Test
    fun `无玩家 region 不纳入已观测`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 0), 1_000L)

        assertTrue(buffer.snapshot(1_000L).regions.isEmpty())
    }

    @Test
    fun `首次中心坐标缺失的 region 不纳入已观测`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 2).copy(centerChunkX = null), 1_000L)

        assertTrue(buffer.snapshot(1_000L).regions.isEmpty())
    }

    @Test
    fun `merge 或 split 瞬态缺失中心坐标时保留既有序列`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 2), 1_000L)
        val first = buffer.snapshot(1_000L).regions.single()

        // merge/split 期间中心坐标可能暂时取不到，但 region 仍在本轮枚举中。
        buffer.offer(input(internalId = 11L, playerCount = 3).copy(centerChunkX = null, centerChunkZ = null), 2_000L)
        val transient = buffer.snapshot(2_000L).regions.single()
        assertEquals(first.regionSequence, transient.regionSequence)
        assertEquals(100, transient.centerChunkX)
        assertEquals(200, transient.centerChunkZ)
        assertEquals(2_000L, transient.lastSeenMs)
        assertEquals(3, transient.playerCount)

        // 坐标恢复后若确实变更，才建立新的 region 序列。
        buffer.offer(input(internalId = 11L, playerCount = 3).copy(centerChunkX = 300, centerChunkZ = 400), 3_000L)
        val regions = buffer.snapshot(3_000L).regions
        val latest = regions.first { it.centerChunkX == 300 }
        assertTrue(latest.regionSequence != first.regionSequence)
    }

    @Test
    fun `destroy 瞬态结束后 retainAlive 清理旧观测`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 1), 1_000L)

        // destroy 时中心坐标可能先短暂缺失，随后 region 从枚举结果消失。
        buffer.offer(input(internalId = 11L, playerCount = 1).copy(centerChunkX = null, centerChunkZ = null), 2_000L)
        assertEquals(1, buffer.snapshot(2_000L).regions.size)
        buffer.retainAlive(emptySet())

        assertTrue(buffer.snapshot(2_000L).regions.isEmpty())
    }

    @Test
    fun `中心坐标变化产生新序列`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 1), 1_000L)
        val first = buffer.snapshot(1_000L).regions.single()

        // 同 id 但中心坐标变化(merge/split)
        buffer.offer(input(internalId = 11L, playerCount = 1).copy(centerChunkX = 300, centerChunkZ = 400), 2_000L)
        val regions = buffer.snapshot(2_000L).regions

        // 旧序列仍在(未过期),新序列并存,且序列号不同
        assertTrue(regions.size >= 1)
        val latest = regions.first { it.centerChunkX == 300 }
        assertTrue(latest.regionSequence != first.regionSequence)
    }

    @Test
    fun `热改保留期不重置活跃序列，缩短后一次清理全部过期区域`() {
        var retention = 1_000L
        var reads = 0
        val buffer = FoliaRegionTickBuffer { reads++; retention }
        buffer.offer(input(internalId = 11L, playerCount = 1), 1_000L)
        buffer.offer(input(internalId = 22L, playerCount = 1), 1_000L)
        val initial = buffer.snapshot(2_000L).regions
        retention = 3_000L
        assertEquals(initial, buffer.snapshot(3_000L).regions)
        retention = 1_000L
        assertTrue(buffer.snapshot(3_000L).regions.isEmpty())
        assertEquals(3, reads)
    }

    @Test
    fun `停止刷新后按保留期过期`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 1_000)
        buffer.offer(input(internalId = 11L, playerCount = 1), 1_000L)

        // 未过期
        assertEquals(1, buffer.snapshot(2_000L).regions.size)
        // 超过保留期
        assertTrue(buffer.snapshot(3_000L).regions.isEmpty())
    }

    @Test
    fun `retainAlive 清理消失的 region`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 1), 1_000L)
        buffer.offer(input(internalId = 22L, playerCount = 1), 1_000L)
        assertEquals(2, buffer.snapshot(1_000L).regions.size)

        // region 11 消失(merge/卸载),region 22 仍在
        buffer.retainAlive(setOf(22L))
        val regions = buffer.snapshot(1_000L).regions
        assertEquals(1, regions.size)
        assertEquals(22L, regions.single().foliaRegionId)
    }

    @Test
    fun `世界汇总按 region 聚合玩家与样本`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 2, world = "world"), 1_000L)
        buffer.offer(input(internalId = 22L, playerCount = 3, world = "world"), 1_000L)
        buffer.offer(input(internalId = 33L, playerCount = 1, world = "world_nether"), 1_000L)

        val snapshot = buffer.snapshot(1_000L)
        assertEquals(2, snapshot.worlds.size)
        val overworld = snapshot.worlds.first { it.worldName == "world" }
        assertEquals(2, overworld.activeRegions)
        assertEquals(5, overworld.playerCount)
    }

    @Test
    fun `tick 报告缺失的 region 不出数值但仍被观测`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 1).copy(tick1m = null), 1_000L)

        val metrics = buffer.snapshot(1_000L).regions.single()
        assertNull(metrics.tpsAvg)
        assertNull(metrics.msptAvg)
        assertEquals(0L, metrics.sampleCount)
        // 但 region 仍被观测(observed=true、有玩家、有坐标)
        assertTrue(metrics.isObserved)
        assertEquals(1, metrics.playerCount)
    }

    @Test
    fun `后续 offer 刷新 tick 数据且保留 lastSeenMs 语义`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 11L, playerCount = 1).copy(tick1m = null), 1_000L)
        // 第一次无报告,第二次有报告
        buffer.offer(input(internalId = 11L, playerCount = 1), 2_000L)

        val metrics = buffer.snapshot(2_000L).regions.single()
        assertNotNull(metrics.tpsAvg)
        assertEquals(2_000L, metrics.lastSeenMs)
    }

    private fun input(
        internalId: Long,
        playerCount: Int,
        world: String = "world",
        tick1m: TickValues? = tickValues(),
    ): RegionTickInput = RegionTickInput(
        internalId = internalId,
        worldName = world,
        centerChunkX = 100,
        centerChunkZ = 200,
        playerCount = playerCount,
        entityCount = 42,
        chunkCount = 64,
        tick1m = tick1m,
    )

    @Test
    fun `实体与区块计数随明细与世界汇总透出`() {
        val buffer = FoliaRegionTickBuffer(expireAfterMs = 60_000)
        buffer.offer(input(internalId = 1L, playerCount = 2).copy(entityCount = 100, chunkCount = 50), 1_000L)
        buffer.offer(input(internalId = 2L, playerCount = 1).copy(entityCount = 40, chunkCount = 30), 1_000L)
        // 第二次刷新验证计数可更新
        buffer.offer(input(internalId = 1L, playerCount = 2).copy(entityCount = 120, chunkCount = 55), 2_000L)

        val snapshot = buffer.snapshot(2_000L)
        val first = snapshot.regions.single { it.foliaRegionId == 1L }
        assertEquals(120, first.entityCount)
        assertEquals(55, first.chunkCount)
        val world = snapshot.worlds.single()
        assertEquals(160, world.entityCount)
        assertEquals(85, world.chunkCount)
    }

    private fun tickValues(): TickValues = TickValues(
        collectedTicks = 1200,
        utilisation = 0.5,
        tpsAvg = 20.0,
        tpsWorst5 = 19.5,
        tpsWorst1 = 19.0,
        msptAvg = 25.0,
        msptWorst5 = 30.0,
        msptWorst1 = 35.0,
    )
}
