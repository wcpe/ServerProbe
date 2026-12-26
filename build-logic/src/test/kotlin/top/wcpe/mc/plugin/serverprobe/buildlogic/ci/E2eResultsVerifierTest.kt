package top.wcpe.mc.plugin.serverprobe.buildlogic.ci

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class E2eResultsVerifierTest {

    @Test
    fun `所有期望场景均为 PASS 时通过`() {
        val files = mapOf("a.properties" to "# 注释\nstatus=PASS\nmessage=ok\n")
        val outcome = E2eResultsVerifier.verify(files, listOf("a"))

        assertFalse(outcome.failed)
        assertEquals(1, outcome.expectedCount)
        assertTrue(outcome.missing.isEmpty())
        assertEquals(setOf("a"), outcome.results.keys)
        assertEquals("PASS", outcome.results.getValue("a").status)
        assertNull(outcome.results.getValue("a").failureDetails)
    }

    @Test
    fun `失败场景保留诊断信息且与缺失场景分开报告`() {
        val details = "status=FAIL\nmessage=握手失败"
        val files = mapOf("a.properties" to "status=PASS\n", "b.properties" to "$details\n")
        val outcome = E2eResultsVerifier.verify(files, listOf("a", "b", "c"))

        assertTrue(outcome.failed)
        assertEquals(3, outcome.expectedCount)
        assertEquals(listOf("c"), outcome.missing)
        assertEquals(setOf("a", "b"), outcome.results.keys)
        assertTrue(outcome.results.getValue("a").passed)
        val failure = outcome.results.getValue("b")
        assertFalse(failure.passed)
        assertEquals("FAIL", failure.status)
        assertEquals(details, failure.failureDetails)
    }

    @Test
    fun `没有产出结果时所有期望场景按原顺序列为缺失`() {
        val expected = listOf("c", "a", "b")
        val outcome = E2eResultsVerifier.verify(emptyMap(), expected)

        assertTrue(outcome.failed)
        assertTrue(outcome.results.isEmpty())
        assertEquals(expected, outcome.missing)
    }

    @Test
    fun `已有结果但缺少 status 字段时判失败`() {
        val files = mapOf("a.properties" to "message=没有状态\n")
        val outcome = E2eResultsVerifier.verify(files, listOf("a"))

        assertTrue(outcome.failed)
        assertTrue(outcome.missing.isEmpty())
        assertNull(outcome.results.getValue("a").status)
    }

    @Test
    fun `只读取场景结果并且拒绝未列入清单的无状态结果`() {
        val names = listOf("a.properties", "process-ledger.properties", "readme.txt", "unexpected.properties")
        val outcome = E2eResultsVerifier.verify(names, listOf("a")) { file ->
            when (file) {
                "a.properties" -> "status=PASS\n"
                "unexpected.properties" -> "message=未知结果\n"
                else -> error("不应读取 $file")
            }
        }

        assertTrue(outcome.failed)
        assertEquals(setOf("a", "unexpected"), outcome.results.keys)
        assertTrue(outcome.results.getValue("a").passed)
        assertNull(outcome.results.getValue("unexpected").status)
    }

    @Test
    fun `期望清单为空时即使已有结果通过也判失败`() {
        val outcome = E2eResultsVerifier.verify(mapOf("a.properties" to "status=PASS\n"), emptyList())

        assertTrue(outcome.failed)
        assertEquals(0, outcome.expectedCount)
        assertTrue(outcome.missing.isEmpty())
        assertTrue(outcome.results.getValue("a").passed)
    }

    @Test
    fun `解析 properties 时按首个等号切分且后值覆盖前值`() {
        val text = "# 注释\n\nstatus=FAIL\n  status = PASS  \nmessage=a=b\nno-equals\n"
        assertEquals(mapOf("status" to "PASS", "message" to "a=b"), E2eResultsVerifier.parseProperties(text))
    }
}
