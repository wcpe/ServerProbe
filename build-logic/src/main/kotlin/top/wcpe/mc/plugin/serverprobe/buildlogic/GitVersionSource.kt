package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.util.concurrent.TimeUnit

/** 让 Gradle 跟踪版本探测结果，保留无 Git 时的降级和每条命令的超时上限。 */
abstract class GitVersionSource : ValueSource<VersionResolver.Result, GitVersionSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val workingDirectory: DirectoryProperty
    }

    override fun obtain(): VersionResolver.Result {
        val directory = parameters.workingDirectory.get().asFile
        return VersionResolver.fromGitOutput(
            runGit(directory, "describe", "--tags", "--exact-match", "--match", "v*"),
            runGit(directory, "rev-parse", "--short=8", "HEAD"),
        )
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
