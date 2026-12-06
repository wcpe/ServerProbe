package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 跨超时边界的运维动作状态登记。
 *
 * 写动作一旦已进主线程就可能继续产生副作用；此时绝不能把超时包装成确定失败。
 * 本登记册只保存少量近期状态，让面板能凭回执里的操作号查询最终结果。
 */
internal object ServerOpsOperations {

    private const val MAX_ENTRIES = 128
    private const val RETAIN_MS = 10L * 60L * 1000L

    private data class Record(
        val description: String,
        val createdAt: Long,
        @Volatile var status: String,
        @Volatile var detail: String,
        @Volatile var finishedAt: Long,
    )

    private val records = ConcurrentHashMap<String, Record>()

    /** 登记一个已排队动作，返回操作号。 */
    fun begin(description: String): String {
        prune()
        val id = UUID.randomUUID().toString()
        records[id] = Record(description, System.currentTimeMillis(), "QUEUED", "", 0L)
        return id
    }

    fun running(id: String) {
        records[id]?.status = "RUNNING"
    }

    fun success(id: String, detail: String = "") = finish(id, "SUCCEEDED", detail)

    fun failure(id: String, detail: String) = finish(id, "FAILED", detail)

    fun cancelled(id: String) = finish(id, "CANCELLED", "超时前未开始，已取消")

    private fun finish(id: String, status: String, detail: String) {
        records[id]?.let {
            it.status = status
            it.detail = detail
            it.finishedAt = System.currentTimeMillis()
        }
    }

    /**
     * `operation.status` 动作的返回结构。
     *
     * 固定六键，强类型承载（见 .claude/rules/strong-typing.md）；
     * 与 [Record] 分开定义是因为 Record 是可变登记项（@Volatile 字段随时被主线程改写），
     * 而返回值是查询一刻的不可变快照——快照拿去序列化时不会再变。
     */
    data class StatusSnapshot(
        val id: String,
        val description: String,
        val status: String,
        val detail: String,
        val createdAt: Long,
        val finishedAt: Long,
    )

    /** 查询一个操作；不存在时抛 `KEY_NOT_FOUND`。 */
    fun status(id: String): StatusSnapshot {
        prune()
        val record = records[id] ?: throw ServerOpsFailure.noKey("操作不存在或已过期：$id")
        return StatusSnapshot(
            id = id,
            description = record.description,
            status = record.status,
            detail = record.detail,
            createdAt = record.createdAt,
            finishedAt = record.finishedAt,
        )
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - RETAIN_MS
        records.entries.removeIf { it.value.finishedAt in 1 until cutoff }
        if (records.size <= MAX_ENTRIES) return
        records.entries
            .sortedBy { it.value.createdAt }
            .take(records.size - MAX_ENTRIES)
            .forEach { records.remove(it.key, it.value) }
    }
}
