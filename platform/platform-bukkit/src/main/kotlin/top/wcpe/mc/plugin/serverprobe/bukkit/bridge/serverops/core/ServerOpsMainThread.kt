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

    /*
     * 含业务线程阻塞段的动作（如白名单增删的档案查询）整体作为一个被跟踪操作执行：
     * 动作提交到工作线程，业务调用方最多等 TIMEOUT_SECONDS；超时但动作仍在执行时
     * 返回带操作号的 OPERATION_IN_PROGRESS——绝不出现「面板收到无操作号的失败回执，
     * 而写入稍后仍然落账」的不可对账状态。工作线程内部可再用 call() 切主线程，
     * 等待方向是「业务→工作→主」，不存在主线程等主线程的死锁。
     */
    private val trackedExecutor = java.util.concurrent.Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "serverops-tracked-op").apply { isDaemon = true }
    }

    /** 整体跟踪执行一个含阻塞段的动作；超时语义与 [call] 一致，操作号覆盖整个动作。 */
    fun <T> trackedCall(description: String, block: () -> T): T {
        if (Bukkit.isPrimaryThread()) return block()

        val operationId = ServerOpsOperations.begin(description)
        // 结果包进 Result 传递：工作线程的异常不借 ExecutionException 绕道，错误码原样保留。
        val future = trackedExecutor.submit<Result<T>> {
            ServerOpsOperations.running(operationId)
            runCatching(block)
                .onSuccess { ServerOpsOperations.success(operationId) }
                .onFailure { ServerOpsOperations.failure(operationId, it.message ?: it.javaClass.simpleName) }
        }
        val waited = runCatching { future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        val outcome = waited.getOrElse { error -> throw waitFailure(description, operationId, error) }
        return outcome.getOrElse { error ->
            throw error as? ServerOpsFailure
                ?: ServerOpsFailure("INTERNAL_ERROR", "$description 执行失败：" + (error.message ?: error.javaClass.simpleName))
        }
    }

    /**
     * 在 [trackedCall] 的工作线程**内部**切主线程：只负责调度与回传，不带自己的
     * 超时和操作登记——整套动作的对账在外层操作号上。若这里再开一份独立计时，
     * 外层超时后内层会把同一动作记成 FAILED，而主线程变更随后其实成功落账，
     * 操作状态与事实自相矛盾。等待不设上限：主线程迟迟不调度时操作保持
     * IN_PROGRESS 可查，是如实状态而非谎言。
     */
    fun <T> callWithinTracked(block: () -> T): T {
        if (Bukkit.isPrimaryThread()) return block()

        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        submit(async = false) {
            runCatching(block)
                .onSuccess { result.set(it) }
                .onFailure { failure.set(it) }
            latch.countDown()
        }
        latch.await()
        failure.get()?.let { throw it }
        return result.get()
    }

    private fun waitFailure(description: String, operationId: String, error: Throwable): ServerOpsFailure {
        if (error is java.util.concurrent.TimeoutException) {
            return ServerOpsFailure(
                "OPERATION_IN_PROGRESS",
                "$description 仍在执行，结果未定；可用 operation.status 查询操作 $operationId",
                metadata = mapOf("operationId" to operationId),
            )
        }
        return ServerOpsFailure("INTERNAL_ERROR", "$description 等待执行结果失败：" + (error.message ?: error.javaClass.simpleName))
    }
}
