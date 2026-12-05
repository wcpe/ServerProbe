package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import org.bukkit.Bukkit
import org.bukkit.World
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsReflect

/**
 * 运行诊断类动作（从 Paper API 能直接拿到的那几件）。
 *
 * 两个动作都是「面板上少一个就得让运维去敲命令或看日志」的东西：
 *
 * - `chunk.heat`：哪片区块在堆实体。TPS 掉了但世界总数看着正常时，答案通常在这里。
 *   实现上遍历 `world.entities` 一次分桶，而**不用** `Chunk#getEntities`——后者会强制加载
 *   区块（Paper 文档明说），在诊断接口里制造卡顿就本末倒置了。
 * - `tick.samples`：Paper 的 `Server#getTickTimes()` 是纳秒级的近期采样，比只有一个
 *   MSPT 均值有信息量：均值 30ms 可能是均匀的，也可能是每 5 秒卡 200ms。
 *
 * 写操作 `world.viewdistance` 已归入 settings 域 [top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsWorldSettings]，
 * 这里只留只读诊断。
 */
internal object ServerOpsExtras {

    /** 每片区块的实体数（降序 top-N）+ 世界级汇总。 */
    fun chunkHeat(worldName: String?, limit: Int): Map<String, Any?> {
        val worlds: List<World> = if (worldName == null) {
            Bukkit.getWorlds()
        } else {
            listOf(Bukkit.getWorld(worldName) ?: throw ServerOpsFailure.noKey("世界 $worldName 不存在"))
        }
        val result = worlds.map { world ->
            val buckets = HashMap<Long, Int>(1024)
            var total = 0
            // 一次遍历全量实体：比逐区块 getEntities 便宜，且没有「顺手加载区块」的副作用。
            for (entity in world.entities) {
                runCatching {
                    val location = entity.location
                    val key = chunkKey(location.blockX shr 4, location.blockZ shr 4)
                    buckets[key] = (buckets[key] ?: 0) + 1
                    total++
                }
            }
            val top = buckets.entries
                .sortedByDescending { it.value }
                .take(limit)
                .map { entry ->
                    linkedMapOf<String, Any?>(
                        "x" to chunkX(entry.key),
                        "z" to chunkZ(entry.key),
                        "entities" to entry.value,
                    )
                }
            linkedMapOf<String, Any?>(
                "world" to world.name,
                "chunks" to buckets.size,
                "entities" to total,
                "busiest" to top,
                "averagePerChunk" to if (buckets.isEmpty()) 0.0 else (total.toDouble() / buckets.size),
            )
        }
        return linkedMapOf(
            "collectedAt" to System.currentTimeMillis(),
            "worlds" to result,
            "note" to "按区块统计实体密度（不包含方块实体）；仅统计实体所在区块",
        )
    }

    /** 近期 tick 耗时分布（Paper 的 getTickTimes，单位纳秒 → 毫秒）。 */
    fun tickSamples(limit: Int): Map<String, Any?> {
        val raw = ServerOpsReflect.call("getTickTimes") as? LongArray
            ?: throw ServerOpsFailure.invalid("当前服务端不支持 getTickTimes（非 Paper 内核）")
        val current = ServerOpsReflect.call("getCurrentTick") as? Int
        val layout = tickTimesLayout(Bukkit.getBukkitVersion(), Bukkit.getVersion())
        val chronological = when (layout) {
            TickTimesLayout.RING -> chronologicalTickTimes(raw, current)
            TickTimesLayout.CHRONOLOGICAL -> raw
            TickTimesLayout.DURATION_SORTED, TickTimesLayout.UNKNOWN -> null
        }
        val millis = (chronological ?: raw).map { it / 1_000_000.0 }
        if (millis.isEmpty()) {
            return linkedMapOf("available" to false, "samples" to emptyList<Double>())
        }
        val sorted = millis.sorted()
        fun percentile(p: Double): Double {
            val index = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
            return sorted[index]
        }
        return linkedMapOf(
            "available" to true,
            "sampleCount" to millis.size,
            "averageMs" to millis.average(),
            "p50Ms" to percentile(0.50),
            "p95Ms" to percentile(0.95),
            "p99Ms" to percentile(0.99),
            "maxMs" to sorted.last(),
            "sampleOrder" to if (chronological != null) "time" else "unavailable",
            "samples" to (chronological?.map { it / 1_000_000.0 }?.takeLast(limit) ?: emptyList()),
            "sampleNote" to if (chronological != null) {
                null
            } else {
                "当前 Paper 构建的 getTickTimes 不提供时间顺序样本，统计值仍有效；明细样本置空以避免误报"
            },
            "currentTick" to current,
        )
    }


    /*
     * Paper 的 tickTimes5s 是未旋转的环形数组。主线程任务执行时 currentTick 已递增，
     * currentTick % size 是当前 tick 即将写入的位置；已完成的样本只到这里之前。
     */
    internal fun chronologicalTickTimes(raw: LongArray, currentTick: Int?): LongArray {
        if (currentTick == null || raw.isEmpty()) return raw
        val start = Math.floorMod(currentTick, raw.size)
        val rotated = LongArray(raw.size) { index -> raw[(start + index) % raw.size] }
        val populated = (currentTick - 1).coerceIn(0, raw.size)
        return rotated.copyOfRange(rotated.size - populated, rotated.size)
    }

    internal enum class TickTimesLayout {
        RING,
        DURATION_SORTED,
        CHRONOLOGICAL,
        UNKNOWN,
    }

    /*
     * Paper 同一 Bukkit 版本内换过实现：1.21.9 build 47 及之前仍是环形数组；
     * build 48 起的 TickReportData 已按耗时排序，无法还原时间顺序；
     * 1.21.10 起 MSPTData 才按时间顺序复制原始样本。无法识别构建号时宁缺毋滥。
     */
    internal fun tickTimesLayout(bukkitVersion: String, serverVersion: String): TickTimesLayout {
        val match = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?").find(bukkitVersion) ?: return TickTimesLayout.UNKNOWN
        val major = match.groupValues[1].toInt()
        val minor = match.groupValues[2].toInt()
        val patch = match.groupValues[3].toIntOrNull() ?: 0
        if (major != 1) return if (major > 1) TickTimesLayout.CHRONOLOGICAL else TickTimesLayout.RING
        if (minor != 21) return if (minor > 21) TickTimesLayout.CHRONOLOGICAL else TickTimesLayout.RING
        if (patch != 9) return if (patch > 9) TickTimesLayout.CHRONOLOGICAL else TickTimesLayout.RING
        val build = Regex("^1\\.21\\.9-(\\d+)-").find(serverVersion)?.groupValues?.get(1)?.toIntOrNull()
            ?: return TickTimesLayout.UNKNOWN
        return if (build >= 48) TickTimesLayout.DURATION_SORTED else TickTimesLayout.RING
    }

    private fun chunkKey(x: Int, z: Int): Long = (x.toLong() shl 32) xor (z.toLong() and 0xFFFFFFFFL)

    private fun chunkX(key: Long): Int = (key shr 32).toInt()

    private fun chunkZ(key: Long): Int = key.toInt()
}
