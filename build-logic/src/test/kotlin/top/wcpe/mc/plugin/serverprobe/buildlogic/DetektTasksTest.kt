package top.wcpe.mc.plugin.serverprobe.buildlogic

import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.DetektCreateBaselineTask
import io.gitlab.arturbosch.detekt.DetektGenerateConfigTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 直接核验任务图、治理参数和输出声明。 */
class DetektTasksTest {
    @Test
    fun `模块检查覆盖主任务且保留独立源集与基线任务`() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("java")
        project.registerDetekt("1.8")
        val tasks = project.tasks
        val check = tasks.getByName("check")
        val detekt = tasks.named("detekt", Detekt::class.java).get()
        assertTrue(detekt in check.taskDependencies.getDependencies(check))
        val rules = project.file("config/detekt/detekt.yml")
        val reports = setOf("xml", "txt", "html", "sarif", "md")
        for (suffix in listOf("", "Main", "Test")) {
            val analysis = tasks.named("detekt$suffix", Detekt::class.java).get()
            assertTrue(analysis.buildUponDefaultConfig)
            assertFalse(analysis.ignoreFailures)
            assertEquals("1.8", analysis.jvmTarget)
            assertEquals(setOf(rules), analysis.config.files)
            assertEquals(reports.map { "detekt$suffix.$it" }.toSet(), analysis.outputs.files.files.map { it.name }.toSet())
            val baseline = tasks.named("detektBaseline$suffix", DetektCreateBaselineTask::class.java).get()
            assertEquals(setOf(rules), baseline.config.files)
            assertTrue(baseline.buildUponDefaultConfig.get())
            val name = if (suffix.isEmpty()) "detekt-baseline.xml" else "detekt-${suffix.lowercase()}.xml"
            assertEquals(project.file(name), baseline.baseline.get().asFile)
        }
        val generate = tasks.named("detektGenerateConfig", DetektGenerateConfigTask::class.java).get()
        assertEquals(rules, generate.configFile.get().asFile)
    }

    @Test
    fun `Folia 的分析和基线任务都使用 Java 17`() {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("java")
        project.registerDetekt("17")
        val tasks = project.tasks
        assertEquals("17", tasks.named("detekt", Detekt::class.java).get().jvmTarget)
        assertEquals("17", tasks.named("detektBaseline", DetektCreateBaselineTask::class.java).get().jvmTarget)
    }
}
