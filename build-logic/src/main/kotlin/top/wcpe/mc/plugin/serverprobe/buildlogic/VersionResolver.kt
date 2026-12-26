package top.wcpe.mc.plugin.serverprobe.buildlogic

/** 统一解析根项目版本，保证发行物、测试夹具与门禁使用同一版本。 */
object VersionResolver {
    const val DEVELOPMENT_FALLBACK = "0.0.0-dev.local"

    private val stableTagPattern = Regex("^v(\\d+)\\.(\\d+)\\.(\\d+)$")

    enum class Source {
        EXPLICIT_PROPERTY,
        EXACT_TAG,
        DEVELOPMENT_COMMIT,
        DEVELOPMENT_FALLBACK,
    }

    data class Result(
        val version: String,
        val source: Source,
        val tag: String? = null,
        val commit: String? = null,
    )

    /** 只用已探测到的事实解析版本，便于在不依赖 Git 的单元测试中验证优先级。 */
    fun fromInputs(
        explicitVersion: String?,
        exactTag: String?,
        commit: String?,
    ): Result {
        explicitVersion?.trim()?.takeIf(String::isNotEmpty)?.let {
            return Result(it, Source.EXPLICIT_PROPERTY, commit = commit)
        }
        exactTag?.let(::versionFromStableTag)?.let { version ->
            return Result(version, Source.EXACT_TAG, exactTag, commit)
        }
        commit?.trim()?.takeIf(String::isNotEmpty)?.let { shortSha ->
            return Result("0.0.0-dev.$shortSha", Source.DEVELOPMENT_COMMIT, commit = shortSha)
        }
        return Result(DEVELOPMENT_FALLBACK, Source.DEVELOPMENT_FALLBACK)
    }

    /** Git 输出里只保留稳定标签和合法的提交短哈希。 */
    fun fromGitOutput(tags: String?, commit: String?): Result = fromInputs(
        explicitVersion = null,
        exactTag = tags?.lineSequence()?.map(String::trim)?.firstOrNull(::isStableTag),
        commit = commit?.trim()?.takeIf { it.matches(Regex("[0-9a-fA-F]{7,40}")) },
    )

    fun isStableTag(tag: String): Boolean = stableTagPattern.matches(tag)

    fun versionFromStableTag(tag: String): String? = stableTagPattern.matchEntire(tag)?.let { match ->
        match.groupValues.drop(1).joinToString(".")
    }
}
