package top.wcpe.mc.plugin.serverprobe.buildlogic.ci

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 仅读取插件注册的任务及其属性，避免读取开发机的真实 E2E 结果。 */
class CiVerificationTasksTest {
    private val project = ProjectBuilder.builder().build().also {
        it.pluginManager.apply("serverprobe.ci-verification")
    }

    @Test
    fun `四个 CI 入口绑定各自的任务类型`() {
        val tasks = project.tasks
        assertDoesNotThrow<Unit> {
            tasks.named("verifyBytecodeGate", VerifyBytecodeGateTask::class.java)
            tasks.named("generateOsvScanInput", GenerateOsvScanInputTask::class.java)
            tasks.named("coverageSummary", CoverageSummaryTask::class.java)
            tasks.named("verifyE2eResults", VerifyE2eResultsTask::class.java)
        }
    }

    @Test
    fun `OSV 任务向 Gradle 声明依赖清单输入与扫描文件输出`() {
        val task = project.tasks.named("generateOsvScanInput", GenerateOsvScanInputTask::class.java).get()
        assertEquals(setOf(project.file("deps.txt")), task.inputs.files.files)
        assertEquals(setOf(project.file("osv-scanner.json")), task.outputs.files.files)
    }

    @Test
    fun `独立汇总覆盖率会先运行子模块测试和报告任务`() {
        val root = ProjectBuilder.builder().build()
        val child = ProjectBuilder.builder().withParent(root).withName("library").build()
        root.pluginManager.apply("serverprobe.ci-verification")
        child.pluginManager.apply("java")
        child.pluginManager.apply("jacoco")

        val summary = root.tasks.named("coverageSummary", CoverageSummaryTask::class.java).get()
        val report = child.tasks.getByName("jacocoTestReport")
        val test = child.tasks.getByName("test")
        assertTrue(report in summary.taskDependencies.getDependencies(summary))
        assertTrue(test in report.taskDependencies.getDependencies(report))
    }

    @Test
    fun `没有结果文件的任务失败并携带缺失场景`() {
        val task = project.tasks.named("verifyE2eResults", VerifyE2eResultsTask::class.java).get()
        task.expectedScenarios.set(listOf("no-such-scenario"))
        val failure = assertThrows(E2eVerificationException::class.java) { task.verify() }
        assertEquals(listOf("no-such-scenario"), failure.outcome.missing)
    }
}
