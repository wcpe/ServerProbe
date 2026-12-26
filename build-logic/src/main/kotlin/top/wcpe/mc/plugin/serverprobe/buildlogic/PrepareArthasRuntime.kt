package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.inject.Inject

/** 将两个版本的归档解包到任务独占的输出目录，执行时只依赖声明的输入。 */
abstract class PrepareArthasRuntime @Inject constructor(
    private val fileSystem: FileSystemOperations,
) : DefaultTask() {
    @get:Input abstract val legacyVersion: Property<String>
    @get:Input abstract val modernVersion: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val legacyArchive: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val modernArchive: RegularFileProperty

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        val runtimes = listOf(
            legacyVersion.get() to legacyArchive.get().asFile,
            modernVersion.get() to modernArchive.get().asFile,
        ).distinctBy { it.first }
        val root = outputDirectory.get().asFile
        fileSystem.delete { delete(root) }
        runtimes.forEach { (version, archive) ->
            val output = root.resolve(version)
            require(output.parentFile == root && version != "." && version != "..") { "无效的 Arthas 版本目录" }
            Files.createDirectories(output.toPath())
            extractArthasRuntime(archive, output)
        }
        root.resolve("runtime.properties").writeText(
            "legacy-version=${legacyVersion.get()}\nmodern-version=${modernVersion.get()}\n",
        )
    }

    private fun extractArthasRuntime(archive: java.io.File, output: java.io.File) {
        val jarNames = listOf("arthas-core.jar", "arthas-boot.jar", "arthas-agent.jar", "arthas-spy.jar")
        // async-profiler 原生库（仅 4.x 含）：Arthas 运行期按 `libasyncProfiler.so` 查找，
        // 官方包内为平台后缀命名，提取时统一改名为 Arthas 期望的文件名。
        val asyncProfilerLibraries = listOf(
            "async-profiler/libasyncProfiler-linux-x64.so" to "libasyncProfiler-linux-x64.so",
            "async-profiler/libasyncProfiler-linux-arm64.so" to "libasyncProfiler-linux-arm64.so",
            "async-profiler/libasyncProfiler-mac.dylib" to "libasyncProfiler-mac.dylib",
        )
        // vmtool 的 JNI 库（仅 4.x 含）：Arthas 的 VmToolCommand 静态初始化时从
        // **arthas-core.jar 所在目录下的 `lib/<平台库名>`** 定位（File(codeSourceLocation).resolve("lib").resolve(name)），
        // 官方包里就在 lib/ 下。不按这个布局摆，vmtool 恒报
        // `no ArthasJniLibrary in java.library.path`。
        // 只带 x64（本平台目标）；其余平台缺库时 vmtool 结构化降级，不影响其他命令。
        val vmToolLibraries = listOf(
            "lib/libArthasJniLibrary-x64.so" to "lib/libArthasJniLibrary-x64.so",
        )
        ZipFile(archive).use { packaging ->
            jarNames.forEach { name ->
                val entry = packaging.getEntry(name) ?: error("官方 Arthas 发行包缺少：$name")
                packaging.getInputStream(entry).use { input ->
                    Files.copy(input, output.toPath().resolve(name))
                }
            }
            asyncProfilerLibraries.forEach { (source, target) ->
                packaging.getEntry(source)?.let { entry ->
                    packaging.getInputStream(entry).use { input ->
                        Files.copy(input, output.toPath().resolve(target))
                    }
                }
            }
            // vmtool 的 JNI 库需落在 `lib/` 子目录（Arthas 按 core jar 旁的 lib/<name> 查找）
            vmToolLibraries.forEach { (source, target) ->
                packaging.getEntry(source)?.let { entry ->
                    val destination = output.toPath().resolve(target)
                    destination.parent?.let(Files::createDirectories)
                    packaging.getInputStream(entry).use { input ->
                        Files.copy(input, destination)
                    }
                }
            }
        }
        ZipFile(output.toPath().resolve("arthas-core.jar").toFile()).use { core ->
            mapOf("META-INF/LICENSE" to "LICENSE", "META-INF/NOTICE" to "NOTICE").forEach { (source, target) ->
                val entry = core.getEntry(source) ?: error("Arthas Core 缺少许可证文件：$source")
                core.getInputStream(entry).use { input ->
                    Files.copy(input, output.toPath().resolve(target))
                }
            }
        }
        // checksum manifest：4 个 jar + 实际提取到的原生库（存在才写；3.1.1 无原生库则跳过）
        val nativeLibraries = asyncProfilerLibraries.map { it.second } + vmToolLibraries.map { it.second }
        val checksummed = jarNames + nativeLibraries.filter { Files.isRegularFile(output.toPath().resolve(it)) }
        val manifest = checksummed.joinToString("\n") { name -> "$name=${sha256(output.toPath().resolve(name))}" }
        output.resolve("sha256.properties").writeText(manifest + "\n")
    }

    private fun sha256(file: java.nio.file.Path): String = MessageDigest.getInstance("SHA-256")
        .digest(Files.readAllBytes(file))
        .joinToString("") { byte -> "%02x".format(byte) }
}
