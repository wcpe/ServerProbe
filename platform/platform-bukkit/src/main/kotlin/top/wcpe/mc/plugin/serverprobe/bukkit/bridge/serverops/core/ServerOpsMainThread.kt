package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import org.bukkit.Bukkit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 把「必须在服务器主线程执行」的 Bukkit 调用切回主线程。
 *
 * 等待超时分两种绝不能混淆的情形：
 * - 任务还没开始：用原子门取消，保证超时后不会突然补写；
 * - 任务已经开始：副作用结果未定，返回 `OPERATION_IN_PROGRESS` 并登记操作号，绝不能谎报确定失败。
 */
internal object ServerOpsMainThread {

    /** 最多等多久（秒）。业务桥单条命令预算 5s，这里必须小于它。 */
    private const val TIMEOUT_SECONDS = 4L

    private const val QUEUED = 0
    private const val RUNNING = 1
    private const val DONE = 2
    private const val CANCELLED = 3

    /**
     * 切主线程执行并回传结果；超时/异常以 [ServerOpsFailure] 抛出。
     *
     * 线程模型说明：传统 Bukkit/Paper 上 `Bukkit.isPrimaryThread()` 为真时直接执行，
     * 避免「主线程等主线程」死锁。Folia 没有全局主线程（`isPrimaryThread` 恒 false），
     * `submit(async=false)` 经 TabooLib 落到 **global region 线程**——它只适合访问
     * 服务器全局状态，不是任何 region 私有状态（世界/实体）的合法上下文。
     * 因此 Folia 上能否走这条路径由 [ServerOpsFoliaPolicy] 在分派入口裁决，
     * 本类不提供 region 归属调度，调用方不得假设「切过来就一定合法」。
     */
    fun <T> call(description: String, block: () -> T): T {
        if (Bukkit.isPrimaryThread()) return block()

        val operationId = ServerOpsOperations.begin(description)
        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        val state = AtomicInteger(QUEUED)
        val task = submit(async = false) {
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                latch.countDown()
                return@submit
            }
            ServerOpsOperations.running(operationId)
            runCatching(block)
                .onSuccess {
                    result.set(it)
                    ServerOpsOperations.success(operationId)
                }
                .onFailure {
                    failure.set(it)
                    ServerOpsOperations.failure(operationId, it.message ?: it.javaClass.simpleName)
                }
            state.set(DONE)
            latch.countDown()
        }
        if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            timeout(description, operationId, state, task)
        }
        failure.get()?.let { throw it }
        return result.get()
    }

    private fun timeout(description: String, operationId: String, state: AtomicInteger, task: PlatformExecutor.PlatformTask) {
        if (state.compareAndSet(QUEUED, CANCELLED)) {
            runCatching { task.cancel() }
            ServerOpsOperations.cancelled(operationId)
            throw ServerOpsFailure("SERVER_BUSY", "$description 等待主线程超时（${TIMEOUT_SECONDS}s）；任务未开始，已取消")
        }
        if (state.get() == RUNNING) {
            throw ServerOpsFailure(
                "OPERATION_IN_PROGRESS",
                "$description 仍在执行，结果未定；可用 operation.status 查询操作 $operationId",
                metadata = mapOf("operationId" to operationId),
            )
        }
    }

    /** 查询跨超时边界的操作状态。 */
    fun operationStatus(id: String): ServerOpsOperations.StatusSnapshot = ServerOpsOperations.status(id)
}
