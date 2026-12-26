package top.wcpe.mc.plugin.serverprobe.core.bridge.dispatch

import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionResult
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 异步请求只向业务池提交一次。独立计时，业务位全部占满时也能触发超时。 */
internal class AsyncBusinessDispatch(private val workers: ThreadPoolExecutor) {
    private val pending = ConcurrentHashMap.newKeySet<Call>()
    private val timer = ScheduledThreadPoolExecutor(1, { runnable ->
        Thread(runnable, "serverprobe-business-timeout").apply { isDaemon = true }
    }).apply { removeOnCancelPolicy = true }

    // 完成回执可能同步执行插件回调。仅超时和关闭走独立通知，避免堵住计时器和停机线程。
    // 接单时预留通知位，直到回调返回才释放；即使插件回调不退出，也只有上限内的在途请求。
    private val limit = workers.maximumPoolSize
    private val slots = Semaphore(limit)
    private val notifications = ThreadPoolExecutor(
        limit,
        limit,
        workers.getKeepAliveTime(TimeUnit.SECONDS),
        TimeUnit.SECONDS,
        ArrayBlockingQueue(limit),
        { runnable -> Thread(runnable, "serverprobe-business-reply").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    fun submit(
        timeoutMs: Long,
        execute: () -> ActionResult,
        record: (ActionResult) -> Unit,
    ): CompletableFuture<ActionResult> {
        if (!slots.tryAcquire()) return CompletableFuture.completedFuture(rejection().also(record))
        return Call(execute, record).start(timeoutMs)
    }

    fun rejection(): ActionResult = if (workers.isShutdown) {
        ActionResult.fail("探针已停止")
    } else {
        ActionResult.fail("BUSINESS_BUSY", "业务派发已满，请稍后重试")
    }

    /** 宿主先停止接单；在关闭计时器前，为所有在途调用确定失败回执。 */
    fun shutdown() {
        pending.forEach { it.finish(ActionResult.fail("探针已停止"), End.ABORT) }
        timer.shutdownNow()
        notifications.shutdown()
    }

    private enum class End { RESULT, CANCEL, ABORT }

    private inner class Call(execute: () -> ActionResult, private val record: (ActionResult) -> Unit) {
        private val reply = Reply()
        private val task = FutureTask<Unit> {
            val result = runCatching(execute).getOrElse { ActionResult.fail("业务执行异常:${it.javaClass.simpleName}") }
            finish(result, End.RESULT)
        }

        @Volatile
        private var alarm: ScheduledFuture<*>? = null

        fun start(timeoutMs: Long): CompletableFuture<ActionResult> {
            reply.onCancel = { finish(ActionResult.fail("业务执行已取消"), End.CANCEL) }
            pending.add(this)
            try {
                workers.execute(task)
                // 只有已接纳的请求才挂定时器。任务可能先完成，发布句柄后需再检查一次。
                if (this in pending) {
                    alarm = timer.schedule({
                        finish(ActionResult.fail("业务执行异常或超时:TimeoutException"), End.ABORT)
                    }, timeoutMs, TimeUnit.MILLISECONDS)
                    if (this !in pending) alarm?.cancel(false)
                }
            } catch (_: RejectedExecutionException) {
                finish(rejection(), End.RESULT)
            }
            return reply
        }

        /** 移除成功者是唯一收尾方，先记账再通知等待者；忽略中断的插件仍占原业务位。 */
        fun finish(result: ActionResult, end: End): Boolean {
            if (!pending.remove(this)) return false
            reply.onCancel = null
            alarm?.cancel(false)
            if (end != End.RESULT) task.cancel(true)
            record(result)
            if (end == End.ABORT) {
                notifyFailure(result)
            } else {
                slots.release()
                if (end == End.RESULT) reply.complete(result)
            }
            return true
        }

        private fun notifyFailure(result: ActionResult) {
            val delivery = Runnable {
                try {
                    reply.complete(result)
                } finally {
                    slots.release()
                }
            }
            try {
                notifications.execute(delivery)
            } catch (_: RejectedExecutionException) {
                // 队列容量覆盖全部预留位。只有并发关闭已停掉通知池时，才由最后的收尾方送达。
                delivery.run()
            }
        }
    }

    /** 取消等待不撤销底层超时保护；要求中断时才参与终态竞争。完成后断开宿主引用。 */
    private class Reply : CompletableFuture<ActionResult>() {
        @Volatile
        var onCancel: (() -> Boolean)? = null

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = when {
            isDone -> isCancelled
            !mayInterruptIfRunning -> super.cancel(false)
            onCancel?.invoke() == true -> super.cancel(true)
            else -> isCancelled
        }
    }
}
