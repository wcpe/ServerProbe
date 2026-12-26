package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * helper 子进程外置注入（方案③）。
 *
 * self-attach 被 JDK 9+ 默认禁止（`Can not attach to current VM`），而**跨进程** attach 是允许的
 * （arthas-boot 同款原理）：本类以同一 `java.home` 的 java 可执行文件 spawn 一个一次性 helper 进程，
 * 由 helper 进程对目标 PID 执行 `attach + loadAgent` 后立即退出。
 *
 * helper 类与本类同在发行 Jar 内，故 classpath 与被加载的 agent 路径是同一个 Jar。
 * 超时或非零退出码均视为失败（错误输出截断回传，供 MCP 状态消息展示）。
 */
class SubprocessAttacher(
    private val javaExecutable: () -> Path = ::defaultJavaExecutable,
    private val waitForMillis: Long = 30_000L,
) : DynamicAttacher {

    override fun attach(agentJar: Path): DynamicAttachResult = runCatching {
        require(Files.isRegularFile(agentJar)) { "ServerProbe Agent 文件不存在" }
        val agentPath = agentJar.toAbsolutePath().toString()
        val started = System.nanoTime()
        val process = ProcessBuilder(
            javaExecutable().toString(),
            "-cp", agentPath,
            HELPER_CLASS,
            currentProcessIdValue(),
            agentPath,
        ).redirectErrorStream(true).start()

        try {
            awaitResult(process, started)
        } finally {
            reap(process)
        }
    }.getOrElse { failure ->
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        DynamicAttachResult(false, "helper 进程启动失败:${failure.message}")
    }

    /** 只读管道当前可用的字节，不等文件尾；写满前缀后仍持续排空，避免子进程卡在写操作。 */
    private fun awaitResult(process: Process, started: Long): DynamicAttachResult {
        val budget = TimeUnit.MILLISECONDS.toNanos(waitForMillis.coerceAtLeast(0))
        val input = process.inputStream
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val prefix = ByteArray(ERROR_CHARS * 4)
        var size = 0
        var exited = false
        while (true) {
            if (Thread.interrupted()) throw InterruptedException("等待子进程时被中断")
            val remaining = budget - (System.nanoTime() - started)
            if (remaining <= 0) return DynamicAttachResult(false, "helper 进程 ${waitForMillis}ms 内未退出")
            val available = input.available()
            if (available > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size, available))
                val copied = count.coerceIn(0, prefix.size - size)
                buffer.copyInto(prefix, size, 0, copied)
                size += copied
            } else if (exited) {
                break
            } else {
                exited = process.waitFor(minOf(remaining, POLL_NANOS), TimeUnit.NANOSECONDS)
            }
        }
        return if (process.exitValue() == 0) {
            DynamicAttachResult(true, "helper 子进程注入成功")
        } else {
            val error = String(prefix, 0, size, Charsets.UTF_8).take(ERROR_CHARS)
            DynamicAttachResult(false, "helper 注入失败:$error")
        }
    }

    private fun reap(process: Process) {
        try {
            if (process.isAlive) process.destroyForcibly().waitFor(REAP_MILLIS, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }

    private companion object {
        const val ERROR_CHARS = 200
        const val POLL_NANOS = 5_000_000L
        const val REAP_MILLIS = 250L
        /** 发行 Jar 内的一次性注入入口（同 Jar 既作 helper classpath 又作被加载 agent）。 */
        const val HELPER_CLASS = "top.wcpe.mc.plugin.serverprobe.diagnostics.arthas.SubprocessAttachMain"
    }
}

/** 优先取当前 JVM 同款 java 可执行文件,保证 helper 与服务器运行时一致。 */
internal fun defaultJavaExecutable(): Path {
    val name = if (System.getProperty("os.name").lowercase().contains("win")) "java.exe" else "java"
    return Paths.get(System.getProperty("java.home"), "bin", name)
}
