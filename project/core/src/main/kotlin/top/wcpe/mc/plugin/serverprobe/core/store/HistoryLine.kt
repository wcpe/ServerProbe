package top.wcpe.mc.plugin.serverprobe.core.store

import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** 投递前冻结目标、保留策略和序列化结果。即使随后重载或卸载，也不再访问平台配置。 */
internal class HistoryLine(
    val root: Path,
    val serverId: String,
    timestampMs: Long,
    val policy: HistoryPrunePolicy,
    val jsonLine: String,
) {
    val path: Path = MetricHistoryFile.resolvePath(root, serverId, timestampMs)
}

/** 保存同一个实例、同一天的连续记录。批次由调用方按目标路径切分。 */
internal class HistoryFileAppender {
    private var pruned: Path? = null

    fun append(lines: List<HistoryLine>) {
        val first = lines.first()
        Files.createDirectories(first.path.parent)
        val content = if (lines.size == 1) first.jsonLine else lines.joinToString("") { it.jsonLine }
        Files.write(first.path, content.toByteArray(Charsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        if (pruned != first.path) {
            MetricHistoryFile.prune(first.root, first.serverId, first.policy) {
                ProbeLogger.warn("清理历史指标文件失败:${it.message}")
            }
            pruned = first.path
        }
    }
}
