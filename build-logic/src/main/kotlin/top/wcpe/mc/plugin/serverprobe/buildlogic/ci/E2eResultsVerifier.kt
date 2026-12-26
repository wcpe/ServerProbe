package top.wcpe.mc.plugin.serverprobe.buildlogic.ci

import java.io.Serializable

/**
 * 校验 mc-testkit 的 E2E 结果文件是否全部 PASS、期望场景是否都有结果。
 *
 * 结果文件名形如 `<scenario>.properties`，`scenario` 是 kebab-case 场景名（与 harness 内
 * 判定 `MC_TESTKIT_E2E_SCENARIO` 的字面量一致，不由 Gradle 任务名推导）。
 *
 * 本对象是原先 `.github/workflows/e2e.yml` 内联脚本的等价实现：
 * 跳过注释与空行、按第一个等号切分、非 PASS 与「场景根本没产出结果文件」都判失败。
 */
object E2eResultsVerifier {

    /** 结果文件后缀。 */
    private const val SUFFIX = ".properties"

    /** mc-testkit 的进程台账元数据，不是场景结果文件。 */
    private const val PROCESS_LEDGER_FILE = "process-ledger.properties"

    /** 判定字段。 */
    private const val KEY_STATUS = "status"
    private const val VALUE_PASS = "PASS"

    /** 保留失败文件的原始内容供任务诊断，缺少状态字段也判失败。 */
    class ScenarioResult(val status: String?, text: String) : Serializable {
        val passed = status == VALUE_PASS
        val failureDetails = if (passed) null else text.trimEnd()
    }

    data class Outcome(
        val results: Map<String, ScenarioResult>,
        val missing: List<String>,
        val expectedCount: Int,
    ) : Serializable {
        val failed = expectedCount == 0 || missing.isNotEmpty() || results.values.any { !it.passed }
    }

    fun verify(files: Map<String, String>, expected: List<String>): Outcome =
        verify(files.keys, expected, files::getValue)

    /**
     * 只读取场景结果，忽略进程台账。未列入期望清单的额外场景也必须通过。
     */
    fun verify(fileNames: Collection<String>, expected: List<String>, readText: (String) -> String): Outcome {
        val results = fileNames.asSequence()
            .filter { it.endsWith(SUFFIX) && it != PROCESS_LEDGER_FILE }
            .sorted()
            .associate { file ->
                val text = readText(file)
                file.removeSuffix(SUFFIX) to ScenarioResult(parseProperties(text)[KEY_STATUS], text)
            }
        return Outcome(results, expected.filterNot(results::containsKey), expected.size)
    }

    /**
     * 解析 java properties 风格的文本（与内联脚本同口径：跳过注释与空行，按第一个等号切分）。
     *
     * @param text 文件内容。
     * @return 键值表（后出现的同名键覆盖前者）。
     */
    fun parseProperties(text: String): Map<String, String> {
        val props = LinkedHashMap<String, String>()
        text.lineSequence().forEach { rawLine ->
            val stripped = rawLine.trim()
            if (stripped.isEmpty() || stripped.startsWith("#") || !stripped.contains('=')) {
                return@forEach
            }
            val key = stripped.substringBefore('=').trim()
            val value = stripped.substringAfter('=').trim()
            props[key] = value
        }
        return props
    }
}
