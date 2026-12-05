package top.wcpe.mc.plugin.serverprobe.command

import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.function.submitAsync
import taboolib.module.lang.sendLang
import top.wcpe.mc.plugin.serverprobe.core.forensics.PacketForensicsService

/**
 * `/probe forensics` 子命令的动作执行与输出。
 *
 * 逐包取证默认关闭——它属于**事故现场临时取证**用途：怀疑刷包/攻击时临时开启、抓够样本后关掉，
 * 而不是长期常开。长期记录会产生海量位置同步类流水（实测 88% 是实体移动/转头广播），
 * 既打满机械盘 IO，又因载荷默认不存而缺乏复盘价值。故开启动作放在指令里按需触发。
 *
 * ## 为什么启停一律异步
 * 开启要建库、跑 schema、可能触发存量库迁移整理（数 GB 库需整库重写）；关闭要排空写队列
 * （最多等 [top.wcpe.mc.plugin.serverprobe.core.forensics.SqlitePacketForensicsStore] 的关闭超时）。
 * 两者都含阻塞 IO，在主线程执行会冻结服务器，故经 [submitAsync] 转异步后回执。
 *
 * ## 权限
 * 与 `/probe mcp` 同口径**仅控制台/RCON**：开启取证会把玩家 IP、UUID、包类型写入本地库，
 * 属于敏感诊断能力，不应让游戏内持有权限的玩家自行开启。
 */
internal object ForensicsCommandHandler {

    /** 开启取证；已开启时幂等回执当前状态，驱动不可用时如实回报原因。 */
    fun on(sender: ProxyCommandSender, service: PacketForensicsService) = submitAsync {
        val status = service.enable()
        when {
            status.available -> {
                sender.sendLang("command-forensics-on")
                sender.sendLang("command-forensics-tip")
            }
            service.isPreparing() -> sender.sendLang("command-forensics-preparing")
            else -> sender.sendLang("command-forensics-on-failed", status.unavailableReason ?: "-")
        }
    }

    /** 关闭取证；未开启时同样给出明确回执，避免"命令没反应"的困惑。 */
    fun off(sender: ProxyCommandSender, service: PacketForensicsService) = submitAsync {
        service.disable()
        sender.sendLang("command-forensics-off")
    }

    /** 查看当前取证开关与丢弃计数。 */
    fun status(sender: ProxyCommandSender, service: PacketForensicsService) {
        val status = service.status()
        val key = when {
            status.available -> "command-forensics-status-on"
            service.isPreparing() -> "command-forensics-status-preparing"
            else -> "command-forensics-status-off"
        }
        sender.sendLang(key, status.droppedRecords, status.unavailableReason ?: "-")
    }
}
