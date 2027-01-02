package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.io.InputStream
import java.net.URLClassLoader
import java.util.zip.ZipFile

/**
 * 多个平台适配器共用同一接口。只看完整索引的组件数无法发现重复候选、错选或漏注入。
 * 每个用例使用全新的类加载器，实际执行成品的平台门控、定义解析、容器注入和销毁回调。
 */
internal object LogProviderVerifier {
    private const val ROOT = "top.wcpe.mc.plugin.serverprobe."
    private const val SOURCE = "core.mcp.LogPathProvider"
    private const val TOOL = "core.mcp.LogTailToolProvider"
    private const val REGISTRY = "core.mcp.McpToolProviderRegistry"
    private val platforms = mapOf(
        "org.bukkit.Bukkit" to "bukkit.mcp.BukkitLogPathProvider",
        "net.md_5.bungee.BungeeCord" to "bungee.mcp.BungeeLogPathProvider",
        "com.velocitypowered.api.plugin.Plugin" to "velocity.mcp.VelocityLogPathProvider",
    )

    fun verify(artifact: File, components: Set<String>, runtime: ClassLoader) {
        val providers = ZipFile(artifact).use { jar ->
            val contract = (ROOT + SOURCE).replace('.', '/')
            components.filter { name ->
                val entry = jar.getEntry(name.replace('.', '/') + ".class")
                jar.getInputStream(entry).use { contract in ClassReader(it).interfaces }
            }
        }
        check(providers.toSet() == platforms.values.map { ROOT + it }.toSet()) {
            "日志提供者集合变化，请同步补充平台验证"
        }
        for ((marker, expected) in platforms) {
            for (mode in Mode.entries) {
                Sandbox(artifact, marker, mode, ROOT + expected, runtime).use { it.checkBindings(providers) }
            }
        }
    }

    private enum class Mode { INDEX, MISSING, PARTIAL, INVALID, HIDDEN }

    private class Sandbox(artifact: File, val marker: String, val mode: Mode, val expected: String, runtime: ClassLoader) :
        URLClassLoader(arrayOf(artifact.toURI().toURL()), runtime) {
        private fun type(name: String) = loadClass(ROOT + name)
        private fun singleton(name: String) = type(name).getField("INSTANCE").get(null)

        override fun getResourceAsStream(name: String): InputStream? {
            if (name != IocIndexVerifier.PATH) return super.getResourceAsStream(name)
            return when (mode) {
                Mode.MISSING -> null
                Mode.INVALID -> "v\t999\n".byteInputStream()
                Mode.PARTIAL -> super.getResourceAsStream(name)!!.bufferedReader().useLines { lines ->
                    lines.filterNot { expected in it || ROOT + SOURCE in it }.joinToString("\n").byteInputStream()
                }
                else -> super.getResourceAsStream(name)
            }
        }

        override fun findClass(name: String): Class<*> {
            if (mode == Mode.HIDDEN && name == expected) throw ClassNotFoundException(name)
            // 平台枚举以自身类加载器探测 Bukkit/Bungee/Velocity，必须跟随当前沙盒。
            val bytes = when {
                name == marker || name.removePrefix(ROOT) in setOf(IO, VISITOR) -> platformStub(name)
                name.startsWith("taboolib.common.") ->
                    parent.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
                        ?: return super.findClass(name)
                else -> return super.findClass(name)
            }
            return defineClass(name, bytes, 0, bytes.size)
        }

        fun checkBindings(providers: List<String>) {
            val gate = singleton("ioc.scan.PlatformGate")
            val index = singleton("ioc.metadata.IocIndexReader").invokeMethod("readFromClasspath", this)
            check((index != null) == (mode != Mode.MISSING && mode != Mode.INVALID))
            check((index?.invokeMethod("byClassName", expected) != null) == (mode == Mode.INDEX || mode == Mode.HIDDEN))
            val eligible = providers.mapNotNull { name ->
                if (name == expected && mode == Mode.HIDDEN) {
                    check(runCatching { loadClass(name) }.exceptionOrNull() is ClassNotFoundException)
                    null
                } else {
                    loadClass(name).takeIf { gate.invokeMethod("isMatched", it) == true }
                }
            }
            val selected = if (mode == Mode.HIDDEN) null else expected
            check(eligible.map { it.name } == listOfNotNull(selected)) { "日志提供者门控异常：$marker / $mode" }
            val beans = singleton("ioc.bean.BeanContainer")
            val registry = beans.invokeMethod("getRegistry")!!
            val visitor = singleton("ioc.scan.ComponentVisitor")
            for (candidate in eligible + listOf(type(REGISTRY), type(TOOL))) {
                val definition = checkNotNull(visitor.invokeMethod("resolveDefinition", candidate, index)) {
                    "有效组件未能解析：${candidate.name} / $mode"
                }
                registry.invokeMethod("register", definition)
            }
            beans.invokeMethod("initialize")
            val tool = beans.invokeMethod("getBean", type(TOOL), null)!!
            val tools = tool.invokeMethod("getMcpToolProviderRegistry")!!
            try {
                val injected = tool.invokeMethod("getLogPathRegistry")
                val candidates = beans.invokeMethod("getBeansOfType", type(SOURCE)) as List<*>
                check(candidates.size == eligible.size && injected === candidates.singleOrNull())
                if (injected != null) check(injected.invokeMethod("getLogTools") === tool)
                check(injected?.javaClass?.name == selected) { "日志提供者注入异常：$marker / $mode" }
                check((tool in tools.providers()) == (selected != null))
                if (selected == null) {
                    val reply = tool.invokeMethod("call", "log_tail", null) as Map<*, *>
                    check(reply["available"] == false)
                }
            } finally {
                beans.invokeMethod("shutdown")
            }
            check(tool.invokeMethod("getLogPathRegistry") == null)
            check(tool !in tools.providers()) { "容器停用后仍残留日志工具" }
        }

        private fun Any.providers() = invokeMethod("providers") as List<*>

        // 兼容 Kotlin 内部方法的模块名后缀，找不到或出现歧义时立即失败。
        private fun Any.invokeMethod(name: String, vararg args: Any?): Any? {
            val method = javaClass.declaredMethods.single {
                it.name.substringBefore('$') == name && it.parameterCount == args.size
            }
            method.isAccessible = true
            return method.invoke(this, *args)
        }
    }

    private const val IO = "taboolib.common.platform.function.IOKt"
    private const val VISITOR = "taboolib.common.inject.ClassVisitor"

    // 只补齐平台探测标记和外置 TabooLib 的日志、扫描基类。合成类只存在于本次校验的内存中。
    private fun platformStub(name: String): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null)
        if (name.removePrefix(ROOT) == VISITOR) {
            writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(B)V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(1, 2)
                visitEnd()
            }
        }
        if (name.removePrefix(ROOT) == IO) {
            for (method in listOf("debug", "info", "warning", "severe")) {
                writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, method, "([Ljava/lang/Object;)V", null, null).apply {
                    visitCode()
                    visitInsn(Opcodes.RETURN)
                    visitMaxs(0, 1)
                    visitEnd()
                }
            }
        }
        writer.visitEnd()
        return writer.toByteArray()
    }
}
