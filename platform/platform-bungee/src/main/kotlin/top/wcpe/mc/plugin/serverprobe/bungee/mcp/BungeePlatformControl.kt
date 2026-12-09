package top.wcpe.mc.plugin.serverprobe.bungee.mcp

import net.md_5.bungee.api.CommandSender
import net.md_5.bungee.api.ProxyServer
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

/** BungeeCord 的 MCP 控制台命令适配器。 */
@Service
@PlatformSide(Platform.BUNGEE)
class BungeePlatformControl : PlatformControl {

    @Inject
    lateinit var registry: PlatformControlRegistration

    @PostConstruct
    fun register() {
        if (Platform.CURRENT == Platform.BUNGEE) registry.register(this)
    }

    @PreDestroy
    fun unregister() {
        registry.unregister(this)
    }

    /** 经 TabooLib 的 Bungee 调度器投递，避免 HTTP 工作线程直接触碰代理命令管理器。 */
    override fun execute(request: PlatformCommandRequest): CompletableFuture<PlatformCommandResult> {
        val future = CompletableFuture<PlatformCommandResult>()
        submit(async = false) {
            if (future.isDone) return@submit
            future.complete(dispatch(request))
        }
        return future
    }

    private fun dispatch(request: PlatformCommandRequest): PlatformCommandResult = runCatching {
        val proxy = ProxyServer.getInstance()
        val accepted = proxy.pluginManager.dispatchCommand(capturingConsole(proxy.getConsole(), request.output), request.command)
        val output = request.output.snapshot()
        if (accepted) PlatformCommandResult.success(output)
        else PlatformCommandResult.failure("控制台命令未被代理接受", output)
    }.getOrElse { error ->
        PlatformCommandResult.failure("执行 BungeeCord 控制台命令异常：${error.javaClass.simpleName}", request.output.snapshot())
    }

    /** 以 CommandSender 静态委托包装截获命令回显，同时保留真实控制台行为。 */
    private fun capturingConsole(delegate: CommandSender, output: BoundedCommandOutput): CommandSender =
        CapturingConsole(output, delegate)

    /**
     * CommandSender 四个 sendMessage/sendMessages 重载的静态捕获包装:
     * 接口编译期可见,动态 Proxy 属误用;四个发送方法都是 abstract,
     * `by delegate` 覆盖全部其余方法,这里只重写发送入口做回显捕获。
     */
    private class CapturingConsole(
        private val output: BoundedCommandOutput,
        private val delegate: CommandSender,
    ) : CommandSender by delegate {

        private fun capture(vararg arguments: Any?) {
            arguments.forEach { argument ->
                if (argument is Array<*>) argument.forEach { output.append(it.toString()) }
                else output.append(argument.toString())
            }
        }

        override fun sendMessage(message: String) {
            capture(message); delegate.sendMessage(message)
        }

        override fun sendMessages(vararg messages: String) {
            capture(messages); delegate.sendMessages(*messages)
        }

        override fun sendMessage(vararg components: net.md_5.bungee.api.chat.BaseComponent) {
            capture(components); delegate.sendMessage(*components)
        }

        override fun sendMessage(component: net.md_5.bungee.api.chat.BaseComponent) {
            capture(component); delegate.sendMessage(component)
        }
    }
}
