package top.wcpe.mc.plugin.serverprobe.e2e

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Folia 受控负载隔离判据的纯回归测试。 */
class FoliaIsolationCriterionTest {

    @Test
    fun `基线污染不能伪造负载证据`() {
        val passed = foliaIsolationEvidencePasses(
            baselineTargetP95 = 213.81742016666666,
            baselineControlP95 = 24.077330399999997,
            currentTargetP95 = 34.444112230769235,
            currentControlP95 = 18.61570075,
            minimumIncrease = 6.0,
            maxControlDrift = 6.0,
        )

        assertFalse(passed, "当前差额虽为正，但相对高基线没有扩大，不应视为受控负载证据")
    }

    @Test
    fun `目标不升且对照回落时拒绝`() {
        val passed = foliaIsolationEvidencePasses(
            baselineTargetP95 = 20.0,
            baselineControlP95 = 40.0,
            currentTargetP95 = 20.0,
            currentControlP95 = 5.0,
            minimumIncrease = 6.0,
            maxControlDrift = 6.0,
        )

        assertFalse(passed, "目标没有相对自身基线上升，不能把对照自然回落当作负载证据")
    }

    @Test
    fun `目标未领先对照时即使差额扩大也拒绝`() {
        val passed = foliaIsolationEvidencePasses(
            baselineTargetP95 = 20.0,
            baselineControlP95 = 100.0,
            currentTargetP95 = 30.0,
            currentControlP95 = 35.0,
            minimumIncrease = 6.0,
            maxControlDrift = 6.0,
        )

        assertFalse(passed, "当前 target-control 未达到横向门槛，不能提前结束重试")
    }

    @Test
    fun `差额扩大达到门槛`() {
        val passed = foliaIsolationEvidencePasses(
            baselineTargetP95 = 20.0,
            baselineControlP95 = 18.0,
            currentTargetP95 = 31.0,
            currentControlP95 = 18.0,
            minimumIncrease = 6.0,
            maxControlDrift = 6.0,
        )

        assertTrue(passed)
    }
}
