package top.wcpe.mc.plugin.serverprobe.command

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.function.submitAsync
import taboolib.module.lang.sendLang
import top.wcpe.mc.plugin.serverprobe.core.collector.checkDeadlocksOnce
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
            "deadlocks" -> submitOnce(sender) {
                val count = checkDeadlocksOnce()
                if (count < 0) sender.sendLang("command-deadlocks-unavailable")
                else sender.sendLang("command-deadlocks-result", count)
            }
            "on", "off", "reload" -> submitOnce(sender) {
                if (action == "reload") RuntimeConfigHooks.reload() else RuntimeConfigHooks.setDebug(action == "on")
                sender.sendLang("command-config-applied")
                status(sender, sampler)
            }
            else -> sender.sendLang("command-help-debug")
        }
    }

    /** 单次诊断和重载共享后台操作位，避免控制台重复请求堆积。 */
    private fun submitOnce(sender: ProxyCommandSender, action: () -> Unit) {
        if (!busy.compareAndSet(false, true)) {
            sender.sendLang("command-config-busy")
            return
        }
        runCatching {
            submitAsync {
                val result = runCatching { action() }
                busy.set(false)
                result.onFailure {
                    // 配置错误可能包含敏感文本，只显示异常类型。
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
            if (sampler.isSampling()) "ON" else "OFF", ProbeConfig.cpuSamplePeriodTicks(),
            if (ProbeConfig.deadlockEnabled()) "ON" else "OFF")
    }
}
