package top.wcpe.mc.plugin.serverprobe.buildlogic

import java.io.File
import java.util.concurrent.TimeUnit

/** 统一解析根项目版本，保证发行物、测试夹具与门禁使用同一版本。 */
object VersionResolver {
    const val DEVELOPMENT_FALLBACK = "0.0.0-dev-SNAPSHOT"

    private val stableTagPattern = Regex("^v(\\d+)\\.(\\d+)\\.(\\d+)$")

    enum class Source {
        EXPLICIT_PROPERTY,
        EXACT_TAG,
        NEAREST_STABLE_TAG,
        DEVELOPMENT_FALLBACK,
    }

    data class Result(
        val version: String,
        val source: Source,
        val tag: String? = null,
    )

    /** 只用已探测到的事实解析版本，便于在不依赖 Git 的单元测试中验证优先级。 */
    fun fromInputs(
        explicitVersion: String?,
        exactTag: String?,
        nearestStableTag: String?,
    ): Result {
        explicitVersion?.trim()?.takeIf(String::isNotEmpty)?.let {
            return Result(it, Source.EXPLICIT_PROPERTY)
        }
        exactTag?.let(::versionFromStableTag)?.let { version ->
            return Result(version, Source.EXACT_TAG, exactTag)
        }
        nearestStableTag?.let(::nextSnapshotVersion)?.let { version ->
            return Result(version, Source.NEAREST_STABLE_TAG, nearestStableTag)
        }
        return Result(DEVELOPMENT_FALLBACK, Source.DEVELOPMENT_FALLBACK)
    }

    /** 从稳定版本进入下一小版本开发线，避免快照复用已经正式发布的版本号。 */
    fun nextSnapshotVersion(tag: String): String? = versionFromStableTag(tag)?.let { version ->
        val parts = version.split('.')
        val major = parts[0].toIntOrNull() ?: return@let null
        val minor = parts[1].toIntOrNull() ?: return@let null
        "${major}.${minor + 1}.0-SNAPSHOT"
    }

    /** 从 Git 工作树读取标签事实；Git 不可用时返回无标签结果而不是阻断普通开发构建。 */
    fun resolve(projectDirectory: File, explicitVersion: String?): Result {
        explicitVersion?.trim()?.takeIf(String::isNotEmpty)?.let {
            return Result(it, Source.EXPLICIT_PROPERTY)
        }
        val exactTag = runGit(projectDirectory, "describe", "--tags", "--exact-match", "--match", "v*")
            ?.lineSequence()
            ?.map(String::trim)
            ?.firstOrNull(::isStableTag)
        val nearestStableTag = nearestStableTag(projectDirectory)
        return fromInputs(explicitVersion, exactTag, nearestStableTag)
    }

    fun isStableTag(tag: String): Boolean = stableTagPattern.matches(tag)

    fun versionFromStableTag(tag: String): String? = stableTagPattern.matchEntire(tag)?.let { match ->
        match.groupValues.drop(1).joinToString(".")
    }

    private fun nearestStableTag(projectDirectory: File): String? {
        val tags = runGit(projectDirectory, "tag", "--merged", "HEAD", "--list", "v*")
            ?.lineSequence()
            ?.map(String::trim)
            ?.filter(::isStableTag)
            ?.toList()
            .orEmpty()
        return tags.mapNotNull { tag ->
            val distance = runGit(projectDirectory, "rev-list", "--count", "$tag..HEAD")?.trim()?.toIntOrNull()
            distance?.let { it to tag }
        }.minWithOrNull(compareBy<Pair<Int, String>> { it.first }.thenByDescending { it.second })?.second
    }

    private fun runGit(projectDirectory: File, vararg arguments: String): String? = runCatching {
        val process = ProcessBuilder(listOf("git") + arguments)
            .directory(projectDirectory)
            .redirectErrorStream(true)
            .start()
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) return null
        process.inputStream.bufferedReader().use { it.readText() }
    }.getOrNull()
}
