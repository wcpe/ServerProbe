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
    fun chunkHeat(worldName: String?, limit: Int): ChunkHeatResult {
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
                    ChunkHeatEntry(
                        x = chunkX(entry.key),
                        z = chunkZ(entry.key),
                        entities = entry.value,
                    )
                }
            ChunkHeatWorld(
                world = world.name,
                chunks = buckets.size,
                entities = total,
                busiest = top,
                averagePerChunk = if (buckets.isEmpty()) 0.0 else total.toDouble() / buckets.size,
            )
        }
        return ChunkHeatResult(
            collectedAt = System.currentTimeMillis(),
            worlds = result,
            note = "按区块统计实体密度（不包含方块实体）；仅统计实体所在区块",
        )
    }

    /** 近期 tick 耗时分布（Paper 的 getTickTimes，单位纳秒 → 毫秒）。 */
    fun tickSamples(limit: Int): TickSamplesResult {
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
            /*
             * 原契约在这个降级分支只写 available/samples 两个键，其余键不存在。
             * 这里全部置 null：消费方按「存在才用」读取，键缺失与 null 等价；
             * 统计字段不能编 0——0 是真实值，会让面板把「没数据」当成「tick 耗时为 0」。
             */
            return TickSamplesResult(
                available = false,
                sampleCount = null,
                averageMs = null,
                p50Ms = null,
                p95Ms = null,
                p99Ms = null,
                maxMs = null,
                sampleOrder = null,
                samples = emptyList(),
                sampleNote = null,
                currentTick = null,
            )
        }
        val sorted = millis.sorted()
        fun percentile(p: Double): Double {
            val index = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
            return sorted[index]
        }
        return TickSamplesResult(
            available = true,
            sampleCount = millis.size,
            averageMs = millis.average(),
            p50Ms = percentile(0.50),
            p95Ms = percentile(0.95),
            p99Ms = percentile(0.99),
            maxMs = sorted.last(),
            sampleOrder = if (chronological != null) "time" else "unavailable",
            samples = chronological?.map { it / 1_000_000.0 }?.takeLast(limit) ?: emptyList(),
            sampleNote = if (chronological != null) {
                null
            } else {
                "当前 Paper 构建的 getTickTimes 不提供时间顺序样本，统计值仍有效；明细样本置空以避免误报"
            },
            currentTick = current,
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

/*
 * 返回结构强类型化（替代原先的 `linkedMapOf` 拼装）：
 * 字段名与线上 JSON 键逐字一致，序列化字节不变；键集合编译期固定，按强类型规范必须 data class。
 * `sampleNote` 等可空位直接声明可空：消费方按「存在才用」读取，键缺失与 `"key":null` 等价。
 */

/** `chunk.heat` 的返回。 */
internal data class ChunkHeatResult(
    val collectedAt: Long,
    val worlds: List<ChunkHeatWorld>,
    val note: String,
)

/** 单个世界的区块实体密度汇总。 */
internal data class ChunkHeatWorld(
    val world: String,
    val chunks: Int,
    val entities: Int,
    val busiest: List<ChunkHeatEntry>,
    val averagePerChunk: Double,
)

/** 一片繁忙区块。 */
internal data class ChunkHeatEntry(
    val x: Int,
    val z: Int,
    val entities: Int,
)

/**
 * `tick.samples` 的返回。
 *
 * 空样本（`available=false`）时统计字段为 null——原契约本就只写
 * `available`/`samples` 两个键，消费方按「存在才用」读取，与 null 等价。
 */
internal data class TickSamplesResult(
    val available: Boolean,
    val sampleCount: Int?,
    val averageMs: Double?,
    val p50Ms: Double?,
    val p95Ms: Double?,
    val p99Ms: Double?,
    val maxMs: Double?,
    val sampleOrder: String?,
    val samples: List<Double>,
    val sampleNote: String?,
    val currentTick: Int?,
)
