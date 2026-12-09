package top.wcpe.mc.plugin.serverprobe.bukkit.mcp

import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.submit
import top.wcpe.mc.plugin.serverprobe.core.mcp.BoundedCommandOutput
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlatformCommandRequest
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlatformCommandResult
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlatformControl
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlatformControlRegistration
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.util.concurrent.CompletableFuture

/** Bukkit、Paper 与 Folia 的 MCP 控制台命令适配器。 */
@Service
@PlatformSide(Platform.BUKKIT)
class BukkitPlatformControl : PlatformControl {

    @Inject
    lateinit var registry: PlatformControlRegistration

    /**
     * 平台门接缝。
     *
     * 生产行为与直接写 `Platform.CURRENT == Platform.BUKKIT` 完全一致（就是默认值）；
     * 开这个口子只为了让测试能模拟“运行在 Bukkit 上”或“运行在别的平台上”——
     * `Platform.CURRENT` 是进程级不可变事实，单元测试跑在普通 JVM 上永远不可能是 BUKKIT，
     * 不开口子的话“非本平台不注册”这条真正的不变量根本无从验证。
     */
    internal var isBukkitPlatform: () -> Boolean = { Platform.CURRENT == Platform.BUKKIT }

    /** 平台就绪后注册，避免 core 反向依赖 Bukkit。 */
    @PostConstruct
    fun register() {
        if (isBukkitPlatform()) registry.register(this)
    }

    /** 插件卸载时撤销当前实现，禁止关闭后的命令继续进入 Bukkit。 */
    @PreDestroy
    fun unregister() {
        registry.unregister(this)
    }

    /** 通过 TabooLib 正确切至 Bukkit 主线程，Folia 由其平台调度适配处理。 */
    override fun execute(request: PlatformCommandRequest): CompletableFuture<PlatformCommandResult> {
        val future = CompletableFuture<PlatformCommandResult>()
        submit(async = false) {
            if (future.isDone) return@submit
            future.complete(dispatch(request))
        }
        return future
    }

    /** 在服务器线程执行命令，同时以代理控制台收集有界回显。 */
    private fun dispatch(request: PlatformCommandRequest): PlatformCommandResult = runCatching {
        val accepted = Bukkit.dispatchCommand(capturingConsole(request.output), request.command)
        val output = request.output.snapshot()
        if (accepted) PlatformCommandResult.success(output)
        else PlatformCommandResult.failure("控制台命令未被服务器接受", output)
    }.getOrElse { error ->
        PlatformCommandResult.failure("执行 Bukkit 控制台命令异常：${error.javaClass.simpleName}", request.output.snapshot())
    }

    /** 保持 ConsoleCommandSender 类型的静态委托包装，既转发原控制台又收集命令回显。 */
    private fun capturingConsole(output: BoundedCommandOutput): CommandSender =
        CapturingConsole(output, Bukkit.getConsoleSender())

    /**
     * Kotlin `by` 静态委托的控制台包装:接口编译期可见,动态 Proxy 属误用。
     * 只重写各版本 sendMessage 重载做回显捕获,其余方法全部由委托转发;
     * 接口在新版本新增方法时编译期不需要改动,`by` 自动覆盖。
     */
    private class CapturingConsole(
        private val output: BoundedCommandOutput,
        private val delegate: ConsoleCommandSender,
    ) : ConsoleCommandSender by delegate {

        override fun sendMessage(message: String) {
            output.append(message)
            delegate.sendMessage(message)
        }

        override fun sendMessage(vararg messages: String) {
            messages.forEach { output.append(it.toString()) }
            delegate.sendMessage(*messages)
        }

        override fun sendMessage(sender: java.util.UUID?, message: String) {
            output.append(message)
            delegate.sendMessage(sender, message)
        }

        override fun sendMessage(sender: java.util.UUID?, vararg messages: String) {
            messages.forEach { output.append(it.toString()) }
            delegate.sendMessage(sender, *messages)
        }
    }
}
