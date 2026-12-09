package top.wcpe.mc.plugin.serverprobe.velocity.mcp

import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.proxy.ConsoleCommandSource
import com.velocitypowered.api.proxy.ProxyServer
import net.kyori.adventure.audience.MessageType
import net.kyori.adventure.identity.Identified
import net.kyori.adventure.identity.Identity
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentLike
import net.kyori.adventure.title.TitlePart
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.server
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

/** Velocity 的 MCP 控制台命令适配器。 */
@Service
@PlatformSide(Platform.VELOCITY)
class VelocityPlatformControl : PlatformControl {

    @Inject
    lateinit var registry: PlatformControlRegistration

    /**
     * 平台门接缝。
     *
     * 生产行为与直接写 `Platform.CURRENT == Platform.VELOCITY` 完全一致（就是默认值）；
     * 开这个口子只为了让测试能模拟“运行在 Velocity 上”或“运行在别的平台上”——
     * `Platform.CURRENT` 是进程级不可变事实，单元测试跑在普通 JVM 上永远不可能是 VELOCITY，
     * 不开口子的话“非本平台不注册”这条真正的不变量根本无从验证。
     */
    internal var isVelocityPlatform: () -> Boolean = { Platform.CURRENT == Platform.VELOCITY }

    @PostConstruct
    fun register() {
        if (isVelocityPlatform()) registry.register(this)
    }

    @PreDestroy
    fun unregister() {
        registry.unregister(this)
    }

    /** 使用 Velocity CommandManager 的异步执行入口，不从 MCP HTTP 线程直接调用命令实现。 */
    override fun execute(request: PlatformCommandRequest): CompletableFuture<PlatformCommandResult> {
        val result = CompletableFuture<PlatformCommandResult>()
        val proxy = server<ProxyServer>()
        val source = capturingConsole(proxy.consoleCommandSource, request.output)
        proxy.commandManager.executeAsync(source, request.command).whenComplete { accepted, error ->
            if (result.isDone) return@whenComplete
            val output = request.output.snapshot()
            when {
                error != null -> result.complete(
                    PlatformCommandResult.failure("执行 Velocity 控制台命令异常：${error.javaClass.simpleName}", output),
                )
                accepted == true -> result.complete(PlatformCommandResult.success(output))
                else -> result.complete(PlatformCommandResult.failure("控制台命令未被 Velocity 接受", output))
            }
        }
        return result
    }

    /** 命令源保持 ConsoleCommandSource 类型的静态委托包装，捕获 Audience 的回显消息。 */
    private fun capturingConsole(delegate: ConsoleCommandSource, output: BoundedCommandOutput): CommandSource =
        CapturingConsole(output, delegate)

    /**
     * Audience 全部 sendXxx 入口的静态捕获包装:接口编译期可见,动态 Proxy 属误用。
     * adventure 的 sendXxx 全是 default 方法,若不覆盖则 default 体在本对象上执行,
     * 不会落到真实控制台——因此每个入口都显式捕获后转发,语义与原 Proxy 一致。
     * 非 send 家族的方法由 `by delegate` 整体转发。
     */
    @Suppress("TooManyFunctions")
    private class CapturingConsole(
        private val output: BoundedCommandOutput,
        private val delegate: ConsoleCommandSource,
    ) : ConsoleCommandSource by delegate {

        private fun capture(vararg arguments: Any?) {
            arguments.forEach { argument ->
                if (argument is Array<*>) argument.forEach { output.append(it.toString()) }
                else output.append(argument.toString())
            }
        }

        override fun sendMessage(message: ComponentLike) {
            capture(message); delegate.sendMessage(message)
        }

        override fun sendMessage(message: Component) {
            capture(message); delegate.sendMessage(message)
        }

        override fun sendMessage(message: ComponentLike, type: MessageType) {
            capture(message, type); delegate.sendMessage(message, type)
        }

        override fun sendMessage(message: Component, type: MessageType) {
            capture(message, type); delegate.sendMessage(message, type)
        }

        override fun sendMessage(source: Identified, message: ComponentLike) {
            capture(source, message); delegate.sendMessage(source, message)
        }

        override fun sendMessage(source: Identity, message: ComponentLike) {
            capture(source, message); delegate.sendMessage(source, message)
        }

        override fun sendMessage(source: Identified, message: Component) {
            capture(source, message); delegate.sendMessage(source, message)
        }

        override fun sendMessage(source: Identity, message: Component) {
            capture(source, message); delegate.sendMessage(source, message)
        }

        override fun sendMessage(source: Identified, message: ComponentLike, type: MessageType) {
            capture(source, message, type); delegate.sendMessage(source, message, type)
        }

        override fun sendMessage(source: Identity, message: ComponentLike, type: MessageType) {
            capture(source, message, type); delegate.sendMessage(source, message, type)
        }

        override fun sendMessage(source: Identified, message: Component, type: MessageType) {
            capture(source, message, type); delegate.sendMessage(source, message, type)
        }

        override fun sendMessage(source: Identity, message: Component, type: MessageType) {
            capture(source, message, type); delegate.sendMessage(source, message, type)
        }




        override fun sendActionBar(message: ComponentLike) {
            capture(message); delegate.sendActionBar(message)
        }

        override fun sendActionBar(message: Component) {
            capture(message); delegate.sendActionBar(message)
        }

        override fun sendPlayerListHeader(header: ComponentLike) {
            capture(header); delegate.sendPlayerListHeader(header)
        }

        override fun sendPlayerListHeader(header: Component) {
            capture(header); delegate.sendPlayerListHeader(header)
        }

        override fun sendPlayerListFooter(footer: ComponentLike) {
            capture(footer); delegate.sendPlayerListFooter(footer)
        }

        override fun sendPlayerListFooter(footer: Component) {
            capture(footer); delegate.sendPlayerListFooter(footer)
        }

        override fun sendPlayerListHeaderAndFooter(header: ComponentLike, footer: ComponentLike) {
            capture(header, footer); delegate.sendPlayerListHeaderAndFooter(header, footer)
        }

        override fun sendPlayerListHeaderAndFooter(header: Component, footer: Component) {
            capture(header, footer); delegate.sendPlayerListHeaderAndFooter(header, footer)
        }

        override fun <T : Any> sendTitlePart(part: TitlePart<T>, value: T) {
            capture(part, value); delegate.sendTitlePart(part, value)
        }



    }
}
