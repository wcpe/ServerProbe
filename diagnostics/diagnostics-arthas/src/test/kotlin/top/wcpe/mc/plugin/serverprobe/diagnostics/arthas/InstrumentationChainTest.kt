package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.lang.instrument.Instrumentation
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 三级 Instrumentation 获取链:premain → self-attach → helper 子进程,按序自动选择。 */
class InstrumentationChainTest {

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `子进程保持输出管道打开或提前关闭都受同一时限约束且进程被回收`(@TempDir dir: Path) {
        for (redirect in listOf("", "1>&- 2>&-")) {
            val script = helper(dir, "printf '%s' $$ > \"${'$'}2.pid\"\nread -r line $redirect")
            val result = SubprocessAttacher({ script }, 250).attach(script)
            assertEquals(false, result.successful)
            assertEquals("helper 进程 250ms 内未退出", result.message)
            val pid = Files.readAllLines(dir.resolve("helper.pid")).single()
            assertTrue(Files.notExists(Paths.get("/proc", pid)), "子进程仍存活：$pid")
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `等待被中断时回收子进程并恢复调用线程中断标记`(@TempDir dir: Path) {
        val script = helper(dir, "printf '%s' $$ > \"${'$'}2.pid\"\nread -r line")
        val interrupted = AtomicBoolean()
        val worker = Thread {
            val result = SubprocessAttacher({ script }, 10_000).attach(script)
            interrupted.set(!result.successful && Thread.currentThread().isInterrupted)
        }
        val pidFile = dir.resolve("helper.pid")
        dir.fileSystem.newWatchService().use { watcher ->
            dir.register(watcher, ENTRY_MODIFY)
            worker.start()
            try {
                val changed = watcher.poll(5, TimeUnit.SECONDS) ?: error("子进程未写入 PID")
                assertTrue(changed.pollEvents().any { it.context() == pidFile.fileName })
            } finally {
                worker.interrupt()
                worker.join(5_000)
            }
        }
        assertTrue(interrupted.get())
        val pid = Files.readAllLines(pidFile).single()
        assertTrue(Files.notExists(Paths.get("/proc", pid)))
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `子进程正常退出可用且长错误输出被持续消费只回传前缀`(@TempDir dir: Path) {
        val script = helper(dir, "exit 0")
        val attacher = SubprocessAttacher({ script }, 5_000)
        assertTrue(attacher.attach(script).successful)
        helper(dir, "i=0; while [ ${'$'}i -lt 2048 ]; do printf '${"x".repeat(128)}' >&2; i=${'$'}((i+1)); done; exit 1")
        assertEquals("helper 注入失败:${"x".repeat(200)}", attacher.attach(script).message)
    }

    private fun helper(dir: Path, body: String): Path = dir.resolve("helper").also {
        Files.write(it, "#!/bin/sh\n$body\n".toByteArray())
        check(it.toFile().setExecutable(true))
    }

    private fun fakeInstrumentation(): Instrumentation = Proxy.newProxyInstance(
        javaClass.classLoader,
        arrayOf(Instrumentation::class.java),
    ) { _, _, _ -> null } as Instrumentation

    /** 记录调用序的假 attacher:attach 时记录标签、执行副作用、返回固定结果。 */
    private fun recordingAttacher(
        label: String,
        order: MutableList<String>,
        onAttach: () -> DynamicAttachResult,
    ): DynamicAttacher = object : DynamicAttacher {
        override fun attach(agentJar: java.nio.file.Path): DynamicAttachResult {
            order.add(label)
            return onAttach()
        }
    }

    @Test
    fun `self-attach 被拒后自动尝试 helper 子进程注入`() {
        var current: Instrumentation? = null
        val expected = fakeInstrumentation()
        val order = mutableListOf<String>()
        val access = ArthasInstrumentationAccess(
            { current },
            listOf(
                recordingAttacher("self", order) { DynamicAttachResult(false, "Can not attach to current VM") },
                recordingAttacher("helper", order) {
                    current = expected
                    DynamicAttachResult(true, "helper 子进程注入成功")
                },
            ),
        )

        val result = access.retry(Paths.get("ServerProbe.jar"))

        assertEquals(InstrumentationSource.DYNAMIC_ATTACH, result.source)
        assertTrue(expected === result.instrumentation)
        assertEquals(listOf("self", "helper"), order.toList())
        assertTrue(result.message.contains("helper"), result.message)
    }

    @Test
    fun `helper 也失败时降级原生诊断且消息汇总两级原因`() {
        val order = mutableListOf<String>()
        val access = ArthasInstrumentationAccess(
            { null },
            listOf(
                recordingAttacher("self", order) { DynamicAttachResult(false, "Can not attach to current VM") },
                recordingAttacher("helper", order) { DynamicAttachResult(false, "helper 进程启动失败") },
            ),
        )

        val result = access.retry(Paths.get("ServerProbe.jar"))

        assertEquals(InstrumentationSource.UNAVAILABLE, result.source)
        assertTrue(result.message.contains("Can not attach to current VM"))
        assertTrue(result.message.contains("helper 进程启动失败"))
    }

    @Test
    fun `首个来源成功即自动选择且不执行后续来源`() {
        var current: Instrumentation? = null
        val expected = fakeInstrumentation()
        val order = mutableListOf<String>()
        val access = ArthasInstrumentationAccess(
            { current },
            listOf(
                recordingAttacher("self", order) {
                    current = expected
                    DynamicAttachResult(true, "agentmain 已调用")
                },
                recordingAttacher("helper", order) { throw IllegalStateException("不应执行") },
            ),
        )

        val result = access.retry(Paths.get("ServerProbe.jar"))

        assertEquals(InstrumentationSource.DYNAMIC_ATTACH, result.source)
        assertEquals(listOf("self"), order.toList())
    }
}
