package top.wcpe.mc.plugin.serverprobe.buildlogic.ci

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File
import java.util.concurrent.TimeUnit

/** 按 YAML 节点检验接线，用实际门禁脚本和结果校验器测试拒绝路径；不连接 GitHub。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReleaseWorkflowGateTest {
    private val release = workflow("release")
    private val e2e = workflow("e2e")
    private val jobs = release.node("jobs")
    private val check = jobs.node("check")
    private val run = e2e.node("jobs").node("e2e")
    private val sha = "a".repeat(40)
    private val digest = "b".repeat(64)

    @Test
    fun `只有通过门禁的标签推送能写入正式发布`() {
        val readOnly = mapOf("contents" to "read")
        assertEquals(readOnly, release["permissions"])
        assertEquals(readOnly, e2e["permissions"])
        for (job in listOf(check, jobs.node("e2e"), jobs.node("gate"), run)) {
            assertEquals(readOnly, job["permissions"] ?: readOnly)
        }
        val publish = jobs.node("release")
        assertEquals(mapOf("contents" to "write", "actions" to "read"), publish["permissions"])
        assertEquals(listOf("check", "gate"), publish["needs"])
        assertEquals("github.event_name == 'push' && needs.gate.result == 'success'", publish["if"])
        assertEquals(listOf("check", "e2e"), jobs.node("gate")["needs"])
        assertEquals("always() && github.event_name == 'push'", jobs.node("gate")["if"])
        val action = publish.step("publish")
        assertEquals("softprops/action-gh-release@v3", action["uses"])
        assertEquals("\${{ github.sha }}", action.node("with")["target_commitish"])
        assertEquals("\${{ github.ref_name }}", action.node("with")["tag_name"])
        assertEquals("build/release/release-notes.md", action.node("with")["body_path"])
        assertEquals(true, release.node("on").node("workflow_dispatch").node("inputs").node("version")["required"])
    }

    @Test
    fun `标签必须指向已检出的主干提交且演练版本只能来自显式输入`(@TempDir dir: File) {
        val event = mapOf(
            "GITHUB_EVENT_NAME" to "push", "GITHUB_REF" to "refs/tags/v0.9.0", "GITHUB_REF_NAME" to "v0.9.0",
            "GITHUB_SHA" to sha, "HEAD_SHA" to sha, "TAG_SHA" to sha, "ON_MASTER" to "true", "DELETED" to "false",
            "CANDIDATE_VERSION" to "", "GITHUB_OUTPUT" to "output", "GITHUB_ENV" to "env", "GITHUB_RUN_ATTEMPT" to "1",
        )
        // 只模拟这三次只读查询；错误的分支引用（包括 main）及其他 Git 操作均失败。
        val git = """
            git() {
              case "${'$'}*" in
                'rev-parse HEAD') echo "${'$'}HEAD_SHA" ;;
                "rev-parse --verify ${'$'}{GITHUB_REF}^{commit}") echo "${'$'}TAG_SHA" ;;
                "merge-base --is-ancestor ${'$'}GITHUB_SHA refs/remotes/origin/master") [[ "${'$'}ON_MASTER" == true ]] ;;
                *) return 1 ;;
              esac
            }
        """.trimIndent()
        fun resolve(overrides: Map<String, String>) = execute(dir, check.step("meta"), event + overrides, git)
        assertEquals(0, resolve(emptyMap()))
        assertEquals("ORG_GRADLE_PROJECT_version=0.9.0", dir.resolve("env").readLines().single())
        for (tag in listOf("v0.9", "v0.9.0-rc1", "v0.9.0+meta", "v00.9.0", "0.9.0")) {
            assertNotEquals(0, resolve(mapOf("GITHUB_REF_NAME" to tag, "GITHUB_REF" to "refs/tags/$tag")), tag)
        }
        for (key in listOf("TAG_SHA", "HEAD_SHA", "ON_MASTER", "DELETED")) {
            assertNotEquals(0, resolve(mapOf(key to "invalid")), key)
        }
        val manual = mapOf("GITHUB_EVENT_NAME" to "workflow_dispatch", "GITHUB_REF" to "refs/heads/feature", "DRY_RUN" to "true")
        assertNotEquals(0, resolve(manual))
        assertNotEquals(0, resolve(manual + mapOf("CANDIDATE_VERSION" to "1.2.3", "DRY_RUN" to "false")))
        assertEquals(0, resolve(manual + ("CANDIDATE_VERSION" to "1.2.3")))
        assertEquals("ORG_GRADLE_PROJECT_version=1.2.3", dir.resolve("env").readLines().last())
    }

    @Test
    fun `候选制品整目录归档且验收和发布都解压到约定目录`() {
        val upload = check.step("upload")
        assertEquals("actions/upload-artifact@v7", upload["uses"])
        val options = upload.node("with")
        assertEquals("\${{ steps.meta.outputs.artifact }}", options["name"])
        assertEquals("build/release/", options["path"])
        assertEquals("error", options["if-no-files-found"])
        assertEquals("true", options["archive"]?.toString() ?: "true")
        for (job in listOf(run, jobs.node("release"))) {
            val download = job.step("download")
            assertEquals("actions/download-artifact@v8", download["uses"])
            val inputs = download.node("with")
            assertEquals("build/release", inputs["path"])
            assertEquals("false", inputs["skip-decompress"]?.toString() ?: "false")
        }
    }

    @Test
    fun `同一提交版本和候选制品贯穿构建验收与发布`() {
        val call = jobs.node("e2e")
        assertEquals("check", call["needs"])
        assertEquals("github.event_name == 'push'", call["if"])
        assertEquals("./.github/workflows/e2e.yml", call["uses"])
        assertEquals("all", call.node("with")["scope"])
        assertEquals("\${{ needs.check.outputs.version }}", call.node("with")["version"])
        assertEquals("\${{ inputs.version }}", run.node("env")["ORG_GRADLE_PROJECT_version"])
        val callable = e2e.node("on").node("workflow_call")
        assertEquals(true, callable.node("inputs").node("version")["required"])
        assertEquals(false, e2e.node("on").node("workflow_dispatch").node("inputs").node("version")["required"])
        for (job in listOf(check, run)) {
            assertEquals("\${{ github.sha }}", job.step("checkout").node("with")["ref"])
        }
        assertEquals("\${{ needs.check.outputs.artifact }}", call.node("with")["artifact"])
        assertEquals("\${{ inputs.artifact }}", run.step("download").node("with")["name"])
        assertEquals("\${{ needs.check.outputs.artifact }}", jobs.node("release").step("download").node("with")["name"])
        for (key in listOf("tested_sha", "tested_version", "tested_jar_sha256")) {
            assertEquals("\${{ steps.proof.outputs.$key }}", run.node("outputs")[key])
            assertEquals("\${{ jobs.e2e.outputs.$key }}", callable.node("outputs").node(key)["value"])
            assertEquals("\${{ needs.e2e.outputs.$key }}", jobs.node("gate").step("accept").node("env")[key.uppercase()])
        }
        assertEquals("success() && github.event_name == 'push'", run.step("proof")["if"])
    }

    @Test
    fun `任一作业失败取消跳过或提交版本摘要不符都显式失败`(@TempDir dir: File) {
        val pass = mapOf(
            "CHECK_RESULT" to "success", "E2E_RESULT" to "success", "GITHUB_SHA" to sha, "CHECK_SHA" to sha,
            "TESTED_SHA" to sha, "GITHUB_REF" to "refs/tags/v0.9.0", "VERSION" to "0.9.0", "TESTED_VERSION" to "0.9.0",
            "JAR_SHA256" to digest, "TESTED_JAR_SHA256" to digest,
        )
        val gate = jobs.node("gate").step("accept")
        assertEquals(0, execute(dir, gate, pass))
        for (key in listOf("CHECK_RESULT", "E2E_RESULT")) {
            for (result in listOf("failure", "cancelled", "skipped", "")) {
                assertNotEquals(0, execute(dir, gate, pass + (key to result)), "$key=$result")
            }
        }
        for (key in pass.keys - setOf("CHECK_RESULT", "E2E_RESULT")) {
            assertNotEquals(0, execute(dir, gate, pass + (key to "wrong")), key)
        }
        assertNotEquals(0, execute(dir, gate, pass + mapOf("JAR_SHA256" to "", "TESTED_JAR_SHA256" to "")))
    }

    @Test
    fun `完整验收的十三个结果中任何一项缺失或未通过都不能发布`() {
        val verify = run.step("verify")
        assertEquals("always() && steps.fixtures.outcome == 'success'", verify["if"])
        assertEquals("\${{ steps.verify.outcome }}", run.step("proof").node("env")["VERDICT"])
        assertEquals("./gradlew -x :plugin:jar -x :plugin:taboolibMainTask verifyE2eResults --console=plain", verify["run"])
        assertEquals(
            "\${{ inputs.scope == 'batch1' && env.BATCH1_SCENARIOS || env.ALL_SCENARIOS }}",
            verify.node("env")["EXPECTED_SCENARIOS"],
        )
        val expected = listOf(
            "read-api", "storage-spi", "bridge-fixture", "mcp-diagnostics-paper", "mcp-diagnostics-paper-java21",
            "mcp-diagnostics-spigot", "mcp-diagnostics-bungee", "mcp-diagnostics-velocity", "managed-config-bungee",
            "managed-config-velocity", "managed-auth-reject", "folia-observed-regions", "network-forensics-folia",
        )
        val scenarios = run.node("env").getValueAsText("ALL_SCENARIOS").split(' ')
        assertEquals(expected.sorted(), scenarios.sorted())
        assertEquals(expected.take(3), run.node("env").getValueAsText("BATCH1_SCENARIOS").split(' '))
        val files = scenarios.associate { "$it.properties" to "status=PASS\r\n" }
        assertFalse(E2eResultsVerifier.verify(files, scenarios).failed)
        for (scenario in scenarios) {
            val file = "$scenario.properties"
            val incomplete = E2eResultsVerifier.verify(files - file, scenarios)
            assertTrue(incomplete.failed, scenario)
            assertEquals(listOf(scenario), incomplete.missing)

            val rejected = E2eResultsVerifier.verify(files + (file to "status=FAIL\n"), scenarios)
            assertTrue(rejected.failed, scenario)
            assertTrue(rejected.missing.isEmpty())
            assertEquals("FAIL", rejected.results.getValue(scenario).status)
        }
    }

    @Test
    fun `完整验收使用固定的官方代理制品且不与首批共用缓存`() {
        val bungee = run.step("bungee")
        val checksum = "3c5465b7800e6be44837450d57684c2f48c9fcb8f30be168d57b9f128704bfbb"
        assertEquals("inputs.scope == 'all'", bungee["if"])
        assertEquals("https://github.com/SpigotMC/BungeeCord/releases/download/build/b2119/BungeeCord.jar", bungee.node("env")["BUNGEECORD_URL"])
        assertEquals(checksum, bungee.node("env")["BUNGEECORD_SHA256"])
        val cache = run.step("servers").node("with")
        val prefix = "mc-testkit-jars-\${{ inputs.scope }}-bungee-b2119-$checksum-"
        assertEquals(prefix, cache["restore-keys"])
        assertEquals(prefix + "\${{ hashFiles('build-logic/src/main/kotlin/serverprobe.e2e-verification.gradle.kts') }}", cache["key"])
    }

    @Test
    fun `重新发布前任何一项主干检查未通过或标签变化都必须拒绝`(@TempDir dir: File) {
        val step = jobs.node("release").step("recheck")
        val environment = mapOf(
            "GITHUB_REPOSITORY" to "sample/repo", "GITHUB_SHA" to sha, "GITHUB_REF_NAME" to "v0.9.0",
            "REMOTE_SHA" to sha, "BLOCKED" to "none", "CONCLUSION" to "failure",
        )
        // 仅模拟远端读操作，逐个改变检查结论和标签，验证实际发布脚本的退出状态。
        val stub = """
            gh() {
              case "${'$'}2" in
                repos/sample/repo/actions/workflows/*/runs\?branch=master\&head_sha=${'$'}GITHUB_SHA\&*)
                  if [[ "${'$'}2" == */"${'$'}BLOCKED"/* ]]; then
                    echo "${'$'}GITHUB_SHA:${'$'}CONCLUSION"
                  else
                    echo "${'$'}GITHUB_SHA:success"
                  fi ;;
                repos/sample/repo/commits/refs/tags/v0.9.0) echo "${'$'}REMOTE_SHA" ;;
                *) return 1 ;;
              esac
            }
        """.trimIndent()
        fun recheck(vararg overrides: Pair<String, String>) = execute(dir, step, environment + overrides, stub)
        assertEquals(0, recheck())
        assertNotEquals(0, recheck("REMOTE_SHA" to "moved"))
        for (workflow in listOf("ci.yml", "bytecode-gate.yml", "dependency-scan.yml")) {
            assertNotEquals(0, recheck("BLOCKED" to workflow))
            assertNotEquals(0, recheck("BLOCKED" to workflow, "CONCLUSION" to ""))
        }
    }

    @Test
    fun `演练没有写权限且主干发布只更新滚动预发布`() {
        val snapshot = workflow("snapshot")
        assertEquals(mapOf("contents" to "read"), snapshot["permissions"])
        assertEquals(setOf("workflow_dispatch"), snapshot.node("on").keys)
        val inputs = snapshot.node("on").node("workflow_dispatch").node("inputs")
        assertEquals(true, inputs.node("version")["required"])
        assertEquals(true, inputs.node("dry_run")["default"])
        val publish = snapshot.node("jobs").node("publish")
        assertEquals("snapshot", publish["needs"])
        assertEquals("github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/master' && !inputs.dry_run", publish["if"])
        assertEquals("\${{ needs.snapshot.outputs.previous }}", publish.step("sync_tag").node("env")["PREVIOUS"])
        val options = publish.step("prerelease").node("with")
        assertEquals("snapshot", options["tag_name"])
        assertEquals(true, options["prerelease"])
        assertEquals("\${{ needs.snapshot.outputs.commit }}", options["target_commitish"])
    }

    @Test
    fun `只有主干与合法快照版本可以生成预发布`(@TempDir dir: File) {
        val guard = workflow("snapshot").node("jobs").node("snapshot").step("version_guard")
        val valid = mapOf("VERSION" to "1.2.3-SNAPSHOT", "GITHUB_REF" to "refs/heads/master")
        assertEquals(0, execute(dir, guard, valid))
        for (value in listOf("1.2.3", "v1.2.3-SNAPSHOT", "1.2-SNAPSHOT", "01.2.3-SNAPSHOT", "../1.2.3-SNAPSHOT")) {
            assertNotEquals(0, execute(dir, guard, valid + ("VERSION" to value)), value)
        }
        assertNotEquals(0, execute(dir, guard, valid + ("GITHUB_REF" to "refs/heads/dev")))
    }

    @Test
    fun `正式版同时发布已校验的共享包与独立包`() {
        val action = jobs.node("release").step("publish").node("with")
        val expected = setOf(
            "build/release/ServerProbe-\${{ github.ref_name }}-shared.jar",
            "build/release/ServerProbe-\${{ github.ref_name }}-embedded.jar",
            "build/release/SHA256SUMS.txt",
        )
        assertEquals(expected, action.getValueAsText("files").lines().toSet())
        assertEquals(true, action["fail_on_unmatched_files"])
    }

    private fun workflow(name: String): Map<*, *> {
        val path = "/workflows/$name.yml"
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        return requireNotNull(javaClass.getResourceAsStream(path)) { "缺少工作流资源 $path" }.use { yaml.load(it) }
    }

    private fun Map<*, *>.node(key: String) = this[key] as Map<*, *>
    private fun Map<*, *>.getValueAsText(key: String) = (this[key] as String).trim()
    private fun Map<*, *>.step(id: String) = (this["steps"] as List<*>).filterIsInstance<Map<*, *>>().single { it["id"] == id }

    /** 工作流使用 Bash；Windows 优先选 Git Bash。脚本经标准输入传递，避免引号和换行被命令行重新解释。 */
    private fun execute(dir: File, step: Map<*, *>, env: Map<String, String>, setup: String = ""): Int {
        assertEquals("bash", step["shell"])
        val gitBash = File(System.getenv("ProgramFiles"), "Git/bin/bash.exe")
        val process = ProcessBuilder(if (gitBash.isFile) gitBash.path else "bash", "-se")
            .directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .apply { environment().putAll(env) }.start()
        try {
            process.outputStream.bufferedWriter().use { it.write("$setup\n${step["run"]}\n") }
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "门禁脚本超时")
            return process.exitValue()
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
