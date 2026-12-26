package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class VersionResolverTest {
    @Test
    fun `显式版本优先于标签`() {
        val result = VersionResolver.fromInputs("9.1.0", "v8.0.0", "abc1234")

        assertEquals("9.1.0", result.version)
        assertEquals(VersionResolver.Source.EXPLICIT_PROPERTY, result.source)
    }

    @Test
    fun `当前稳定标签得到裸版本`() {
        val result = VersionResolver.fromInputs(null, "v8.0.0", "abc1234")

        assertEquals("8.0.0", result.version)
        assertEquals(VersionResolver.Source.EXACT_TAG, result.source)
        assertEquals("v8.0.0", result.tag)
        assertEquals("abc1234", result.commit)
    }

    @Test
    fun `非标签提交使用开发版本与短提交哈希`() {
        val result = VersionResolver.fromInputs(null, null, "abc1234")

        assertEquals("0.0.0-dev.abc1234", result.version)
        assertEquals(VersionResolver.Source.DEVELOPMENT_COMMIT, result.source)
        assertEquals("abc1234", result.commit)
    }

    @Test
    fun `没有 Git 提交哈希使用本地开发版本`() {
        val result = VersionResolver.fromInputs(null, "v7.2.1-rc1", null)

        assertEquals(VersionResolver.DEVELOPMENT_FALLBACK, result.version)
        assertEquals(VersionResolver.Source.DEVELOPMENT_FALLBACK, result.source)
    }

    @Test
    fun `只接受三段式稳定标签`() {
        assertEquals("1.2.3", VersionResolver.versionFromStableTag("v1.2.3"))
        assertNull(VersionResolver.versionFromStableTag("1.2.3"))
        assertNull(VersionResolver.versionFromStableTag("v1.2.3-rc1"))
        assertNull(VersionResolver.versionFromStableTag("v1.2"))
    }

    @Test
    fun `探测输出去除换行符并过滤无效标签和提交`() {
        assertEquals(
            VersionResolver.Result("1.2.3", VersionResolver.Source.EXACT_TAG, "v1.2.3", "abcdef12"),
            VersionResolver.fromGitOutput("v1.2.3\r\n", "abcdef12\n"),
        )
        assertEquals(
            VersionResolver.Result("0.0.0-dev.abcdef12", VersionResolver.Source.DEVELOPMENT_COMMIT, commit = "abcdef12"),
            VersionResolver.fromGitOutput("v1.2.3-rc1", "abcdef12\r\n"),
        )
        assertEquals(VersionResolver.Source.DEVELOPMENT_FALLBACK, VersionResolver.fromGitOutput(null, "unknown").source)
    }
}
