package top.wcpe.mc.plugin.serverprobe.core.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class McpArtifactWorkspaceTest {

    @TempDir
    lateinit var directory: Path

    @Test
    fun `工件支持有界分块写入读取列出和删除`() {
        val workspace = McpArtifactWorkspace(directory, ArtifactWorkspaceSettings(maxBytes = 128, retentionMillis = 60_000))

        workspace.writeChunk("thread.txt", "第一段", append = false)
        workspace.writeChunk("thread.txt", "第二段", append = true)

        assertEquals("第一段第二段", workspace.readChunk("thread.txt", 0, 64).content)
        assertEquals("thread.txt", workspace.list().single().name)
        assertTrue(workspace.delete("thread.txt"))
        assertTrue(workspace.list().isEmpty())
    }

    @Test
    fun `清理优先删除最早且已过期的工件`() {
        val workspace = McpArtifactWorkspace(directory, ArtifactWorkspaceSettings(maxBytes = 16, retentionMillis = 60_000))
        workspace.writeChunk("old.txt", "旧内容", append = false)
        Files.setLastModifiedTime(directory.resolve("old.txt"), FileTime.fromMillis(0))
        workspace.cleanup()

        assertTrue(workspace.list().isEmpty())
    }

    @Test
    fun `写入新工件后仍删除最早记录以满足总容量`() {
        val workspace = McpArtifactWorkspace(directory, ArtifactWorkspaceSettings(maxBytes = 10, retentionMillis = Long.MAX_VALUE))
        workspace.writeChunk("z-old.txt", "123456", append = false)
        workspace.writeChunk("a-recent.txt", "1234", append = false)
        // 让修改时间与文件名字典序相反，检验淘汰策略确实优先选择最早的工件。
        Files.setLastModifiedTime(directory.resolve("z-old.txt"), FileTime.fromMillis(0))

        workspace.writeChunk("new.txt", "abcdef", append = false)

        assertEquals(mapOf("a-recent.txt" to 4L, "new.txt" to 6L), workspace.list().associate { it.name to it.size })
    }
}
