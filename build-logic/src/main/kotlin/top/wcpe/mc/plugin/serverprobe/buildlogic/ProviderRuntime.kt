package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import java.io.File
import java.net.URLClassLoader

/**
 * 在隔离验证进程里模拟 Provider 6.5.1 的 Kotlin 共享命名空间。
 * 只读取明确传入的标准库与协程库，不从 Gradle、本机插件或另一个成品包借用组件。
 */
internal class ProviderRuntime(runtime: Set<File>) :
    URLClassLoader(runtime.map { it.toURI().toURL() }.toTypedArray(), getPlatformClassLoader()) {
    private val mapping = object : Remapper(Opcodes.ASM9) {
        override fun map(internalName: String): String =
            if (internalName.startsWith("kotlin/") || internalName.startsWith("kotlinx/coroutines/")) {
                "taboolib/$internalName"
            } else {
                internalName
            }
    }

    override fun findClass(name: String): Class<*> {
        if (!name.startsWith("taboolib.kotlin.") && !name.startsWith("taboolib.kotlinx.coroutines.")) {
            throw ClassNotFoundException(name)
        }
        val path = name.removePrefix("taboolib.").replace('.', '/') + ".class"
        val source = findResource(path) ?: throw ClassNotFoundException(name)
        val reader = source.openStream().use { ClassReader(it) }
        val writer = ClassWriter(0)
        reader.accept(ClassRemapper(writer, mapping), 0)
        val bytes = writer.toByteArray()
        return defineClass(name, bytes, 0, bytes.size)
    }
}
