package top.wcpe.mc.plugin.serverprobe.command

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.function.submitAsync
import taboolib.module.lang.sendLang
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.config.RuntimeConfigHooks
import top.wcpe.mc.plugin.serverprobe.core.cpu.CpuAttributionSampler
import java.util.concurrent.atomic.AtomicBoolean

/** 仅控制台可修改运行模式。读盘、重绑及调度变更统一在后台执行，拒绝重复排队。 */
internal object RuntimeConfigCommand {
    private val busy = AtomicBoolean(false)

    fun run(sender: ProxyCommandSender, action: String, sampler: CpuAttributionSampler) {
        if (!McpCommandHandler.isConsoleSender(sender)) {
            sender.sendLang("command-config-console-only")
            return
        }
        when (action) {
            "status" -> status(sender, sampler)
            "sample" -> sender.sendLang(if (sampler.sampleOnce()) "command-cpu-queued" else "command-cpu-busy")
            "on", "off", "reload" -> applyAsync(sender, action, sampler)
            else -> sender.sendLang("command-help-debug")
        }
    }

    private fun applyAsync(sender: ProxyCommandSender, action: String, sampler: CpuAttributionSampler) {
        if (!busy.compareAndSet(false, true)) {
            sender.sendLang("command-config-busy")
            return
        }
        runCatching {
            submitAsync {
                val result = runCatching {
                    if (action == "reload") RuntimeConfigHooks.reload() else RuntimeConfigHooks.setDebug(action == "on")
                }
                busy.set(false)
                result.onSuccess {
                    sender.sendLang("command-config-applied")
                    status(sender, sampler)
                }.onFailure {
                    // 解析异常可能带有密钥或 YAML 原文，不能回显。
                    sender.sendLang("command-config-failed", it.javaClass.simpleName)
                }
            }
        }.onFailure {
            busy.set(false)
            sender.sendLang("command-config-failed", it.javaClass.simpleName)
        }
    }

    private fun status(sender: ProxyCommandSender, sampler: CpuAttributionSampler) {
        sender.sendLang("command-config-status", if (ProbeConfig.debug()) "debug" else "prod",
            if (sampler.isSampling()) "ON" else "OFF", ProbeConfig.cpuSamplePeriodTicks())
    }
}
