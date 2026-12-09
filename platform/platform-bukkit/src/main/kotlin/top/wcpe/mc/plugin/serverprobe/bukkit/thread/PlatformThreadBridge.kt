package top.wcpe.mc.plugin.serverprobe.bukkit.thread

import org.bukkit.World
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 把必须在该世界 region 线程上执行的 Bukkit 调用切过去——**Folia 必需，普通 Bukkit 退化为原过程**。
 *
 * ## 为什么需要
 *
 * Folia 没有全局主线程：世界状态按 region 划分。在 global region 线程（taboolib 的
 * `submit(async=false)` 在 Folia 上的落点）读取 `world.loadedChunks`、`world.entities`
 * 等 region 私有状态会抛 `IllegalStateException`。
 *
 * ## 为什么只做 region 这一种作用域
 *
 * `serverops` 域的可达性已由上游 `ServerOpsFoliaPolicy` 以 fail-closed 方式裁决（触碰
 * region 状态的动作在 Folia 上直接返回 UNSUPPORTED），不需要这里再提供 entity/global 变体。
 * 当前唯一真实需要 region 上下文的是**世界采集器**——它必须读 `loadedChunks`。
 *
 * ## 死锁规避与有界等待
 *
 * 若调用方已身处该世界 region 线程，直接执行（否则「region 线程等自己」会永久阻塞）。
 * 否则提交并最多等 4 秒，超时抛 [PlatformThreadFailure] 由调用方降级。
 */
object PlatformThreadBridge {

    /** 最多等多久（秒）。世界采样周期 30 秒，给足余量但仍必须有界。 */
    private const val TIMEOUT_SECONDS = 4L

    /**
     * 在 [world] 的 region 线程执行 [block] 并返回结果。
     *
     * 普通 Bukkit 上没有 region 划分，本方法退化为「在主线程执行」（与改造前一致）。
     * Folia 上用世界出生点定位 region——世界级读取在任何 region 上都安全。
     *
     * @throws PlatformThreadFailure 等待超时，或目标线程内执行抛出异常。
     */
    fun <T> callRegion(world: World, description: String, block: () -> T): T {
        val scheduler = PlatformTaskSchedulerLoader.scheduler
            ?: return block() // 装配不可用：退回调用线程直接执行（改造前行为）
        val location = world.spawnLocation
        if (scheduler.isOwnedByCurrentRegion(location)) {
            return block()
        }

        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        scheduler.submitRegion(location) {
            runCatching(block)
                .onSuccess { result.set(it) }
                .onFailure { failure.set(it) }
            latch.countDown()
        }

        if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw PlatformThreadFailure("SERVER_BUSY", "$description 等待 region 线程超时（${TIMEOUT_SECONDS}s）")
        }
        failure.get()?.let { throw it }
        return result.get()
    }
}

/** 线程桥的失败；由调用方决定如何降级。 */
class PlatformThreadFailure(val code: String, message: String) : RuntimeException(message)
