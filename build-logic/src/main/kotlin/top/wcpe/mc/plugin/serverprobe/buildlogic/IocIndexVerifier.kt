package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.net.URLClassLoader
import java.util.zip.ZipFile

/** 从最终 JAR 的注解独立推导 v1 应有的记录，避免按固定组件数或单个文件名放行。 */
object IocIndexVerifier {
    internal const val PATH = "META-INF/taboolib-ioc/index-v1.txt"
    private const val IOC = "top.wcpe.mc.plugin.serverprobe.ioc"
    private val annotationPrefix = "L${IOC.replace('.', '/')}/annotation/"
    private val components = setOf("Component", "Service", "Controller", "Repository", "Aspect", "Configuration")
    private val injection = setOf("Inject", "Resource")
    private val phases = mapOf(
        "PostConstruct" to "POST_CONSTRUCT",
        "PostEnable" to "POST_ENABLE",
        "PreDestroy" to "PRE_DESTROY",
    )

    private data class Record(val kind: String, val owner: String, val member: String = "", val signature: String = "")

    fun verify(artifact: File, generated: File, runtime: Set<File>): Int =
        ProviderRuntime(runtime).use { loader -> verifyWithRuntime(artifact, generated, loader) }

    private fun verifyWithRuntime(artifact: File, generated: File, runtime: ClassLoader): Int {
        val names = verifyContent(artifact, generated.readBytes())
        // 与线上相同，使用读取器自己的加载器，隔离 Gradle 和其他插件提供的资源。
        URLClassLoader(arrayOf(artifact.toURI().toURL()), runtime).use { loader ->
            val reader = loader.loadClass("$IOC.metadata.IocIndexReader")
            val instance = reader.getField("INSTANCE").get(null)
            val index = checkNotNull(reader.getMethod("readFromClasspath", ClassLoader::class.java).invoke(instance, loader)) {
                "成品的 IoC 读取器拒绝了索引"
            }
            val lookup = index.javaClass.getMethod("byClassName", String::class.java)
            check(index.javaClass.getMethod("getSize").invoke(index) == names.size) { "读取器返回的组件数与声明不符" }
            for (name in names) {
                val entry = checkNotNull(lookup.invoke(index, name)) { "成品读取器未命中组件 $name" }
                checkNotNull(entry.javaClass.getMethod("getComponent").invoke(entry)) { "索引只有成员，没有组件 $name" }
            }
        }
        LogProviderVerifier.verify(artifact, names, runtime)
        return names.size
    }

    internal fun verifyContent(artifact: File, generated: ByteArray): Set<String> = ZipFile(artifact).use { jar ->
        val entries = jar.entries().asSequence().toList()
        val resource = entries.singleOrNull { it.name == PATH }
        checkNotNull(resource) { "发行 JAR 必须恰有一份 $PATH" }
        val bytes = jar.getInputStream(resource).use { it.readBytes() }
        check(bytes.contentEquals(generated)) { "成品 IoC 索引与主模块生成结果不一致" }
        val actual = parse(bytes)
        val expected = mutableSetOf<Record>()
        for (entry in entries) {
            if (!entry.name.endsWith(".class")) continue
            jar.getInputStream(entry).use { input ->
                val reader = ClassReader(input)
                reader.accept(
                    Annotations(reader.className.replace('/', '.'), expected),
                    ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
                )
            }
        }
        val names = expected.filter { it.kind == "c" }.mapTo(mutableSetOf()) { it.owner }
        check(names.isNotEmpty()) { "成品未发现 IoC 组件，请核查重定位和打包范围" }
        check(expected == actual) {
            "IoC 索引与字节码不一致，缺失 ${(expected - actual).take(5)}，多余 ${(actual - expected).take(5)}"
        }
        names
    }

    private fun parse(bytes: ByteArray): Set<Record> {
        val lines = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence().iterator()
        check(lines.next() == "v\t1") { "IoC 索引版本不是 v1" }
        val records = mutableSetOf<Record>()
        for (line in lines) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            val width = when (parts[0]) {
                "c" -> 10
                "f" -> 7
                "l", "m" -> 6
                "w" -> 4
                else -> error("当前校验器不支持该 IoC 记录类型，请同步更新索引契约")
            }
            check(parts.size == width && parts[1].isNotBlank()) { "IoC 索引记录列不完整" }
            val record = when (parts[0]) {
                "c" -> Record("c", parts[1])
                "f" -> Record("f", parts[1], parts[2], parts[3])
                "l" -> Record("l", parts[1], parts[2], "${parts[3]}:${parts[4]}(${parts[5]})")
                "m" -> Record("m", parts[1], parts[2], "${parts[3]}(${parts[4]})")
                else -> Record("w", parts[1], parts[2])
            }
            check(records.add(record)) { "重复的 IoC 索引记录 $record" }
        }
        return records
    }

    private fun annotation(descriptor: String, visible: Boolean): String? =
        if (visible && descriptor.startsWith(annotationPrefix)) descriptor.substringAfterLast('/').removeSuffix(";") else null

    private class Annotations(private val owner: String, private val records: MutableSet<Record>) : ClassVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
            if (annotation(descriptor, visible) in components) {
                check(records.add(Record("c", owner))) { "组件重复或具有多重组件注解 $owner" }
            }
            return null
        }

        override fun visitField(access: Int, name: String, desc: String, signature: String?, value: Any?) =
            object : FieldVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    when (annotation(descriptor, visible)) {
                        in injection -> records.add(Record("f", owner, name, Type.getType(desc).className))
                        "Value" -> records.add(Record("w", owner, name))
                    }
                    return null
                }
            }

        override fun visitMethod(access: Int, name: String, desc: String, signature: String?, exceptions: Array<out String>?) =
            object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    val key = annotation(descriptor, visible) ?: return null
                    if (key !in injection && key !in phases) return null
                    check(name != "<init>") { "当前 v1 写入器未覆盖显式构造器注入 $owner" }
                    val params = Type.getArgumentTypes(desc).joinToString(",") { it.className }
                    val method = "${Type.getReturnType(desc).className}($params)"
                    val phase = phases[key]
                    records.add(if (phase == null) Record("m", owner, name, method) else Record("l", owner, name, "$phase:$method"))
                    return null
                }
            }
    }
}
