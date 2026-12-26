package top.wcpe.mc.plugin.serverprobe.bukkit.mcp

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.ModuleVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.RecordComponentVisitor
import org.objectweb.asm.TypePath
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.io.File

/**
 * 多版本矩阵的兼容约束：**本模块的类不得在类型描述符里引用 Folia 内部类型**。
 *
 * <h2>为什么这条不变量必须守</h2>
 * <p>旧版服务器（1.8–1.20 Spigot）在加载我们的平台类时，会**急切解析**成员的类型描述符。
 * 只要某个字段/方法签名上出现 `io.papermc.paper.threadedregions.*`，
 * 在那里就是 `NoClassDefFoundError`，而且往往在插件启用阶段抛——整个探针起不来。
 * 所以 Folia 维度绝不能上主类的签名：实现隔离在独立子模块
 * `platform:platform-bukkit-folia`（Java 17 编译），主模块只持有
 * `FoliaRegionReader` 接口，运行时经 `FoliaRegionReaderLoader` 按名装配。</p>
 *
 * ASM 在不加载平台类的前提下解析签名、描述符和指令中的类型引用。
 * 运行时按类名装配使用的字符串常量不会作为类型引用上报。
 */
class E2eMatrixSmokeContractTest {

    @Test
    @DisplayName("本模块所有类的类型描述符里不出现 Folia 内部类型")
    fun `模块类不暴露Folia类型`() {
        val classesRoot = moduleClassesRoot()
        val classFiles = classesRoot.walkTopDown().filter { it.isFile && it.extension == "class" }.toList()

        assertTrue(
            classFiles.size > MIN_EXPECTED_CLASSES,
            "必须真的扫到了本模块编译产物，否则这条断言会变成“什么都没检查就绿”。实际扫到 ${classFiles.size} 个，根=$classesRoot",
        )

        val offenders = mutableSetOf<String>()
        for (file in classFiles) {
            val reader = ClassReader(file.readBytes())
            val references = object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String): String {
                    if (internalName.startsWith("io/papermc/paper/threadedregions/")) {
                        offenders += "${reader.className} → $internalName"
                    }
                    return internalName
                }
            }
            reader.accept(ClassRemapper(ReferenceSink, references), ClassReader.SKIP_DEBUG)
        }

        assertTrue(
            offenders.isEmpty(),
            "平台类签名里不得出现 Folia 内部类型，否则旧版服务器解析类时会 NoClassDefFoundError：" +
                "Folia 实现隔离在 platform-bukkit-folia 子模块，主模块只持接口，实际=$offenders",
        )
    }

    /** 本模块 main 源集编译产物目录（从已加载类的 codesource 取，随构建目录变化）。 */
    private fun moduleClassesRoot(): File {
        val location = BukkitWorldDetailProvider::class.java.protectionDomain.codeSource.location
        return File(location.toURI())
    }

    /**
     * ClassRemapper 读取类型时已经完成检查。复用无状态访问器以免为每个类构造整棵指令树。
     * 子访问器须非空，否则 ASM 会跳过方法体或注解值中的类型引用。
     */
    private object ReferenceSink : ClassVisitor(Opcodes.ASM9) {
        private val annotation = object : AnnotationVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(name: String?, descriptor: String) = this
            override fun visitArray(name: String?) = this
        }
        private val field = object : FieldVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(descriptor: String, visible: Boolean) = annotation
            override fun visitTypeAnnotation(ref: Int, path: TypePath?, descriptor: String, visible: Boolean) = annotation
        }
        private val method = object : MethodVisitor(Opcodes.ASM9) {
            override fun visitAnnotationDefault() = annotation
            override fun visitAnnotation(descriptor: String, visible: Boolean) = annotation
            override fun visitParameterAnnotation(parameter: Int, descriptor: String, visible: Boolean) = annotation
            override fun visitTypeAnnotation(ref: Int, path: TypePath?, descriptor: String, visible: Boolean) = annotation
            override fun visitInsnAnnotation(ref: Int, path: TypePath?, descriptor: String, visible: Boolean) = annotation
            override fun visitTryCatchAnnotation(ref: Int, path: TypePath?, descriptor: String, visible: Boolean) = annotation
            override fun visitLocalVariableAnnotation(
                ref: Int, path: TypePath?, start: Array<Label>, end: Array<Label>, index: IntArray, descriptor: String, visible: Boolean,
            ) = annotation
        }
        private val record = object : RecordComponentVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(descriptor: String, visible: Boolean) = annotation
            override fun visitTypeAnnotation(ref: Int, path: TypePath?, descriptor: String, visible: Boolean) = annotation
        }
        private val module = object : ModuleVisitor(Opcodes.ASM9) {}

        override fun visitAnnotation(descriptor: String, visible: Boolean) = annotation
        override fun visitTypeAnnotation(ref: Int, path: TypePath?, descriptor: String, visible: Boolean) = annotation
        override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?) = field
        override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?) = method
        override fun visitRecordComponent(name: String, descriptor: String, signature: String?) = record
        override fun visitModule(name: String, access: Int, version: String?) = module
    }

    private companion object {
        private const val MIN_EXPECTED_CLASSES = 10
    }
}
