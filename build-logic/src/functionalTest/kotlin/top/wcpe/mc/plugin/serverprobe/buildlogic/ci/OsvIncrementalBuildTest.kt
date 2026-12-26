package top.wcpe.mc.plugin.serverprobe.buildlogic.ci

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** 只有真实 Gradle 执行才能证明增量命中。夹具不包含 ServerProbe 子工程或外部仓库。 */
class OsvIncrementalBuildTest {
    @Test
    fun `输入不变时跳过清单生成并在输入变化时重新执行`(@TempDir dir: File) {
        dir.resolve("settings.gradle").writeText("rootProject.name = 'osv-test'")
        dir.resolve("build.gradle").writeText("plugins { id 'serverprobe.ci-verification' }")
        val input = dir.resolve("dependencies.txt")
        val output = dir.resolve("report/manifest.json")
        input.writeText("+--- org.slf4j:slf4j-api:2.0.9")
        val runner = GradleRunner.create().withProjectDir(dir).withPluginClasspath()
            // functionalTest 有独立测试 JVM，最小项目可在进程内执行，避免另起守护进程。
            .withDebug(true)
            .withArguments(
                "generateOsvScanInput", "--offline", "--no-build-cache", "--warning-mode", "fail",
                "-PdepsFile=${input.absolutePath}", "-PoutputFile=${output.absolutePath}",
            )
        fun outcome() = runner.build().task(":generateOsvScanInput")?.outcome
        fun verifyManifest(version: String) {
            val expected = mapOf("name" to "org.slf4j:slf4j-api", "version" to version, "ecosystem" to "Maven")
            val result = mapOf("packages" to listOf(mapOf("package" to expected)))
            assertEquals(mapOf("results" to listOf(result)), JsonSlurper().parse(output))
        }
        assertEquals(TaskOutcome.SUCCESS, outcome())
        verifyManifest("2.0.9")
        assertEquals(TaskOutcome.UP_TO_DATE, outcome())
        input.writeText("+--- org.slf4j:slf4j-api:2.0.10")
        assertEquals(TaskOutcome.SUCCESS, outcome())
        verifyManifest("2.0.10")
    }
}
