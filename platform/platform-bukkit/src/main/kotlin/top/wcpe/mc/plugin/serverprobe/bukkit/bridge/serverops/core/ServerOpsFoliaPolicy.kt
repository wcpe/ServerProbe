package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import taboolib.platform.Folia
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ServerOpsBusinessProvider

/**
 * Folia 上 serverops 动作的可达性策略（fail-closed）。
 *
 * ## 为什么不能沿用「切主线程」的假设
 *
 * Folia 没有全局主线程：`submit(async=false)` 经 TabooLib 落到 **global region 线程**。
 * 该线程只有服务器全局状态（命令表、插件管理器、封禁/OP 名单）是合法上下文；
 * 世界、实体、背包、计分板等 region 私有状态必须从持有它的 region 线程访问，
 * 而 region 归属随实体位置/区块而定——一个没有位置上下文的统一入口不可能选对线程。
 * 在 region 调度接入之前，凡触碰 region 状态的动作在 Folia 上直接拒绝，
 * 好过在错误线程上读写出未定行为。
 *
 * ## 放行口径
 *
 * - 文件类动作（`config.*`）：纯磁盘 IO，与线程模型无关；
 * - `operation.status`：纯内存登记表；
 * - 全局名单/注册表类只读（`commands`/`help`/`bans`/`ops`/`whitelist`/`plugin.detail`/`plugin.health`）：
 *   访问的是服务器全局状态，global region 线程是正确上下文；
 * - 网络包级写动作（广播/标题/动作栏/控制台命令/插件启停）：消息发送走 netty 写出，
 *   控制台命令与插件启停本来就定义在 global region 线程执行。
 *
 * 其余一律 UNSUPPORTED。放行清单只会随 region 调度适配逐步扩大，不会在缺少验证时放宽。
 */
internal object ServerOpsFoliaPolicy {

    /** 平台探测口；测试可替换，生产恒为真实 Folia 检测。 */
    internal var isFolia: () -> Boolean = { Folia.isFolia }

    private val ALLOWED_READ: Set<String> = setOf(
        ServerOpsBusinessProvider.ACTION_CONFIG_CATALOG,
        ServerOpsBusinessProvider.ACTION_CONFIG_READ,
        ServerOpsBusinessProvider.ACTION_OPERATION_STATUS,
        ServerOpsBusinessProvider.ACTION_COMMANDS,
        ServerOpsBusinessProvider.ACTION_HELP,
        ServerOpsBusinessProvider.ACTION_BANS,
        ServerOpsBusinessProvider.ACTION_OPS,
        ServerOpsBusinessProvider.ACTION_WHITELIST,
        ServerOpsBusinessProvider.ACTION_PLUGIN_DETAIL,
        ServerOpsBusinessProvider.ACTION_PLUGIN_HEALTH,
    )

    private val ALLOWED_WRITE: Set<String> = setOf(
        ServerOpsBusinessProvider.ACTION_CONFIG_SET,
        ServerOpsBusinessProvider.ACTION_CONFIG_UNSET,
        ServerOpsBusinessProvider.ACTION_COMMAND_EXECUTE,
        ServerOpsBusinessProvider.ACTION_BROADCAST,
        ServerOpsBusinessProvider.ACTION_TITLE,
        ServerOpsBusinessProvider.ACTION_ACTIONBAR,
        ServerOpsBusinessProvider.ACTION_PLUGIN_TOGGLE,
    )

    /** 读动作门禁：Folia 且不在放行清单时抛 UNSUPPORTED。 */
    fun checkRead(action: String) = check(action, ALLOWED_READ)

    /** 写动作门禁：Folia 且不在放行清单时抛 UNSUPPORTED。 */
    fun checkWrite(action: String) = check(action, ALLOWED_WRITE)

    /**
     * 能力清单使用的只读可达性判断。
     *
     * 仅把 Folia 上确实能够执行的动作上报给面板，避免把必然返回
     * `UNSUPPORTED` 的动作渲染成可操作项并制造失败调用。
     */
    internal fun canRead(action: String): Boolean = isAllowed(action, ALLOWED_READ)

    /** 能力清单使用的写动作可达性判断。 */
    internal fun canWrite(action: String): Boolean = isAllowed(action, ALLOWED_WRITE)

    /** 旧治理指令和白名单查询都遵循同一平台写入限制。 */
    internal fun canWriteWhitelist(): Boolean = canWrite(ServerOpsBusinessProvider.ACTION_WHITELIST_UPDATE)

    private fun check(action: String, allowed: Set<String>) {
        if (isAllowed(action, allowed)) return
        throw ServerOpsFailure.unsupported(
            "Folia 上暂不支持动作 $action：该动作访问 region 私有状态，" +
                "需要按实体/区块归属的 region 调度适配，当前仅开放全局状态与文件类动作",
        )
    }

    private fun isAllowed(action: String, allowed: Set<String>): Boolean =
        !isFolia() || action in allowed
}
