package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class VersionResolverTest {
    @Test
    fun `显式版本优先于标签`() {
        val result = VersionResolver.fromInputs("9.1.0", "v8.0.0", "v7.0.0")

        assertEquals("9.1.0", result.version)
        assertEquals(VersionResolver.Source.EXPLICIT_PROPERTY, result.source)
    }

    @Test
    fun `当前稳定标签得到裸版本`() {
        val result = VersionResolver.fromInputs(null, "v8.0.0", "v7.0.0")

        assertEquals("8.0.0", result.version)
        assertEquals(VersionResolver.Source.EXACT_TAG, result.source)
        assertEquals("v8.0.0", result.tag)
        assertEquals("8.1.0-SNAPSHOT", VersionResolver.nextSnapshotVersion("v8.0.0"))
    }

    @Test
    fun `非标签提交进入下一小版本开发线`() {
        val result = VersionResolver.fromInputs(null, null, "v7.2.1")

        assertEquals("7.3.0-SNAPSHOT", result.version)
        assertEquals(VersionResolver.Source.NEAREST_STABLE_TAG, result.source)
    }

    @Test
    fun `没有稳定标签使用明确开发版本`() {
        val result = VersionResolver.fromInputs(null, "v7.2.1-rc1", "v7.2.0-rc1")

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
}
