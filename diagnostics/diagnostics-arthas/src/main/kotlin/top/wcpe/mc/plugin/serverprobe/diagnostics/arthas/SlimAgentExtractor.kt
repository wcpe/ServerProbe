package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/**
 * 从二合一 fat jar 运行期提取「瘦 agent」供动态 attach 使用。
 *
 * 背景：JDK 规范规定 `loadAgent` 会把目标 agent jar 整体追加进 system ClassLoader 的搜索路径。
 * 若直接挂载二合一 fat jar，api 等全部插件类随之泄漏进 system classpath；第三方业务插件的
 * PluginClassLoader 按双亲优先委派解析 `ServerProbeAPI` 时会命中系统副本（其静态状态从未安装），
 * 导致对外桥门面在「MCP 开启动态挂载」的部署形态下整体失效。
 *
 * 修复：attach 前把 fat jar 中 `top/wcpe/mc/plugin/serverprobe/agent/` 前缀下的条目
 * （agent 五件套 + relocate 后的影子 ASM，除此之外无其他内容）拷贝为只含 agent 类的瘦 jar，
 * 挂载该瘦 jar——system classpath 只进 agent 小 jar，api 类永不泄漏。
 * 瘦 jar 与 fat jar 同源提取，类内容按构造一致，无需构建期循环依赖。
 */
object SlimAgentExtractor {

    /** fat jar 中 agent 条目前缀：agent 类与影子 ASM 全部位于其下，且其下别无他物。 */
    private const val AGENT_PREFIX = "top/wcpe/mc/plugin/serverprobe/agent/"

    private const val AGENT_MAIN_CLASS = "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent"

    /** 一次性外置注入进程入口的 jar 条目名（见 [SubprocessAttacher] 的 helper classpath 机制）。 */
    private const val HELPER_CLASS_ENTRY =
        "top/wcpe/mc/plugin/serverprobe/diagnostics/arthas/SubprocessAttachMain.class"

    /**
     * 从 [fatJar] 提取瘦 agent 到 [outputJar]（覆盖写，先写临时文件再原子移动）。
     *
     * @return 提取成功返回 [outputJar]；fat jar 缺失 agent 条目或 IO 失败返回 null（降级由调用方决策）。
     */
    fun extract(fatJar: Path, outputJar: Path): Path? = runCatching {
        require(Files.isRegularFile(fatJar)) { "ServerProbe fat jar 不存在" }
        Files.createDirectories(outputJar.parent)
        val temporary = outputJar.resolveSibling("${outputJar.fileName}.tmp")
        val manifest = Manifest().apply {
            mainAttributes.putValue("Manifest-Version", "1.0")
            mainAttributes.putValue("Premain-Class", AGENT_MAIN_CLASS)
            mainAttributes.putValue("Agent-Class", AGENT_MAIN_CLASS)
            mainAttributes.putValue("Can-Retransform-Classes", "true")
            mainAttributes.putValue("Can-Redefine-Classes", "true")
        }
        var copied = 0
        JarFile(fatJar.toFile()).use { source ->
            JarOutputStream(Files.newOutputStream(temporary), manifest).use { target ->
                val entries = source.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    // helper 注入主类（纯 Java 零依赖）：SubprocessAttacher 以 agent jar 自身为 helper
                    // classpath 启动，缺它则跨进程注入入口不可用；它不含任何 api 引用，入列无泄漏风险。
                    val wanted = !entry.isDirectory &&
                        (entry.name.startsWith(AGENT_PREFIX) || entry.name == HELPER_CLASS_ENTRY)
                    if (wanted) {
                        target.putNextEntry(JarEntry(entry.name))
                        source.getInputStream(entry).use { input -> input.copyTo(target) }
                        target.closeEntry()
                        copied++
                    }
                }
            }
        }
        check(copied > 0) { "fat jar 中未找到 agent 类条目" }
        Files.move(temporary, outputJar, StandardCopyOption.REPLACE_EXISTING)
        outputJar
    }.onFailure {
        println("[ServerProbe][Arthas] 瘦 agent 提取失败: ${it.message}")
    }.getOrNull()
}
