package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class IocIndexVerifierTest {
    @TempDir
    lateinit var temp: File

    private val component = "c\tfixture.Probe\tprobe\tclass\tsingleton\t0\t0\t0\t0\t"
    private val field = "f\tfixture.Probe\tservice\tfixture.Service\t\t0\t1"
    private val hook = "l\tfixture.Probe\tready\tPOST_ENABLE\tvoid\t"
    private val valid = "v\t1\n$component\n$field\n$hook\n"

    @Test
    fun 完整索引可在没有平台类型的环境中验证() {
        assertEquals(setOf("fixture.Probe"), verify(valid))
    }

    @Test
    fun 拒绝无索引或错误的构建产物() {
        for (text in listOf(null, "", "v\t1\n", valid.replace("v\t1", "v\t2"), valid + "c\ttruncated\n")) {
            assertThrows(IllegalStateException::class.java) { verify(text) }
        }
        assertThrows(IllegalStateException::class.java) { verify(valid, "v\t1\n") }
    }

    @Test
    fun 不能只检查总数或只验证组件名() {
        for (text in listOf(
            valid.replace("fixture.Probe", "fixture.Other"),
            valid.replace("fixture.Service", "fixture.Missing"),
            valid.replace("POST_ENABLE", "PRE_DESTROY"),
            valid.replace("$field\n", ""),
            valid.replace("$hook\n", ""),
            valid + "$component\n",
            valid + "$field\n",
            valid + "$hook\n",
        )) {
            assertThrows(IllegalStateException::class.java) { verify(text) }
        }
    }

    @Test
    fun 索引与组件同时缺失也必须失败() {
        assertThrows(IllegalStateException::class.java) { verify("v\t1\n", includeClass = false) }
    }

    private fun verify(text: String?, generated: String = text.orEmpty(), includeClass: Boolean = true): Set<String> {
        val jar = temp.resolve("fixture.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            if (text != null) {
                zip.putNextEntry(ZipEntry(IocIndexVerifier.PATH))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            if (includeClass) {
                zip.putNextEntry(ZipEntry("fixture/Probe.class"))
                zip.write(componentBytes())
                zip.closeEntry()
            }
        }
        return IocIndexVerifier.verifyContent(jar, generated.toByteArray())
    }

    private fun componentBytes(): ByteArray {
        val prefix = "Ltop/wcpe/mc/plugin/serverprobe/ioc/annotation/"
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "fixture/Probe", null, "java/lang/Object", null)
        writer.visitAnnotation("${prefix}Service;", true).visitEnd()
        writer.visitField(Opcodes.ACC_PRIVATE, "service", "Lfixture/Service;", null, null).apply {
            visitAnnotation("${prefix}Inject;", true).visitEnd()
            visitEnd()
        }
        writer.visitMethod(Opcodes.ACC_PUBLIC, "ready", "()V", null, null).apply {
            visitAnnotation("${prefix}PostEnable;", true).visitEnd()
            visitCode()
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 1)
            visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }
}
