package top.wcpe.mc.plugin.serverprobe.bukkit.bridge

import top.wcpe.mc.plugin.serverprobe.api.bridge.BridgeCommandResult
import org.bukkit.Bukkit
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.submit
import taboolib.platform.Folia
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFoliaPolicy
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ServerOpsStatusReader
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaObservedRegionService
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommand
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandHandler
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandRegistry
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.Service
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Bukkit 子服端治理执行器(JianManager ADR-016 探针侧)。
 *
 * 替代退役的 RCON,经平台 API 执行 CP 下发的治理/查询指令(踢/封/解封/白名单/在线列表)。
 * 子服本地视角:对**本子服**生效(踢出/封禁本服在线玩家、增删本服白名单、列本服在线/白名单);
 * 跨服聚合由 CP 对群组内各子服探针结果汇总(本端只管本服)。
 *
 * ## 线程模型
 * 桥命令池调用 [handle]，经 `submit(async = false)` 将 Bukkit 操作投递至主线程或 Folia 全局线程。
 * 状态查询只投递平台快照，桥工作线程等待至多 [SYNC_TIMEOUT_SECONDS] 秒后自行编码或返回失败。
 *
 * ## 形态与自注册
 * `@Service` + `@PlatformSide(BUKKIT)`;IOC 不感知 [PlatformSide] 会在所有平台实例化,故 [register]
 * 在 [PostConstruct] 显式平台门,仅 Bukkit 端自注册到 [BridgeCommandRegistry](沿用 InGameAlertChannel 范式)。
 */
@Service
@PlatformSide(Platform.BUKKIT)
class BukkitBridgeCommandHandler : BridgeCommandHandler {

    /** 治理指令处理器注册中心,初始化完成后自注册。 */
    @Inject
    lateinit var registry: BridgeCommandRegistry

    @Inject(required = false)
    lateinit var foliaRegions: FoliaObservedRegionService

    /**
     * 托管身份在后台加载，可能晚于 IOC。此时只预留快照入口，收到命令时再确认桥已启用。
     * 旧的玩家治理动作保留原有启动门禁，不随快照一起放开。
     */
    @PostConstruct
    fun register() {
        if (Platform.CURRENT != Platform.BUKKIT) return
        registry.register(forBridge(this, ProbeConfig::bridgeEnabled))
        ProbeLogger.info("Bukkit 服务器状态查询入口已注册")
    }

    /**
     * 执行一条治理/查询指令(切回主线程同步等待结果)。
     *
     * @param command 待执行指令。
     * @return 执行结果(成功/输出/失败原因);未知 action 或超时返回失败。
     */
    override fun handle(command: BridgeCommand): BridgeCommandResult {
        if (command.action == ACTION_QUERY_STATE) {
            return queryState(
                schedule = { task -> submit(async = false) { task.run() } },
                capture = ::captureState,
                encode = BukkitServerStateCollector::collectJson,
            )
        }
        val ref = AtomicReference<BridgeCommandResult>()
        val latch = CountDownLatch(1)
        submit(async = false) {
            ref.set(runCatching { dispatch(command) }
                .getOrElse { BridgeCommandResult.fail("执行异常:${it.message}") })
            latch.countDown()
        }
        if (!latch.await(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            return BridgeCommandResult.fail("主线程执行超时")
        }
        return ref.get() ?: BridgeCommandResult.fail("无执行结果")
    }

    /**
     * 主线程内按 action 分派执行。
     *
     * @param command 待执行指令。
     * @return 执行结果。
     */
    @Suppress("DEPRECATION") // Bukkit getOfflinePlayer(name)/BanList String API 跨版本通用,故意用名称态
    internal fun dispatch(command: BridgeCommand): BridgeCommandResult {
        return when (command.action) {
            ACTION_KICK -> kick(command.target, command.reason)
            ACTION_BAN -> ban(command.target, command.reason)
            ACTION_UNBAN -> unban(command.target)
            ACTION_WHITELIST_ADD, ACTION_WHITELIST_REMOVE ->
                changeWhitelist(command.target, command.action == ACTION_WHITELIST_ADD)
            ACTION_LIST -> listOnline()
            ACTION_WHITELIST_LIST -> listWhitelist()
            else -> BridgeCommandResult.fail("未知治理动作:${command.action}")
        }
    }

    /** 在实际执行时取一轮最新统计，排队期间过期的计数不得继续使用。 */
    private fun captureState(): BukkitServerStateCollector.Snapshot {
        val folia = Folia.isFolia
        val stats = if (folia && ::foliaRegions.isInitialized) foliaRegions.worldStatsSnapshot() else emptyMap()
        return BukkitServerStateCollector.capture(folia, stats::get)
    }

    /** 踢出本服在线玩家;不在线视为成功(目标已不在本服)。 */
    private fun kick(name: String, reason: String): BridgeCommandResult {
        val player = Bukkit.getPlayerExact(name)
            ?: return BridgeCommandResult.ok("$name 不在本服在线")
        player.kickPlayer(reason.ifEmpty { DEFAULT_KICK_REASON })
        return BridgeCommandResult.ok("已踢出 $name")
    }

    /**
     * 封禁玩家:经控制台分派 vanilla `ban`命令(写入本服 banned-players)。
     *
     * 用控制台命令而非 `BanList` API:后者在不同 Bukkit/Paper 版本签名漂移(泛型化后 String 重载被弃用/移除),
     * 控制台 `ban`/`pardon`跨版本稳定;且本方法已在主线程([dispatch] 经 submit 切回),分派命令安全。
     * vanilla `ban`自身会踢出在线会话,无需另行 kick。
     */
    private fun ban(name: String, reason: String): BridgeCommandResult {
        val r = reason.ifEmpty { DEFAULT_BAN_REASON }
        val ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "ban $name $r")
        return if (ok) BridgeCommandResult.ok("已封禁 $name") else BridgeCommandResult.fail("封禁命令执行失败:$name")
    }

    /** 解封玩家:经控制台分派 vanilla `pardon`命令(从本服 banned-players 移除)。 */
    private fun unban(name: String): BridgeCommandResult {
        val ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "pardon $name")
        return if (ok) BridgeCommandResult.ok("已解封 $name") else BridgeCommandResult.fail("解封命令执行失败:$name")
    }

    /** 旧治理指令不经过业务域派发，必须在查找玩家档案前执行平台判定。 */
    private fun changeWhitelist(name: String, add: Boolean): BridgeCommandResult {
        if (!ServerOpsFoliaPolicy.canWriteWhitelist()) {
            return BridgeCommandResult.fail("UNSUPPORTED: Folia 白名单只读")
        }
        Bukkit.getOfflinePlayer(name).isWhitelisted = add
        return BridgeCommandResult.ok(if (add) "已加入白名单:$name" else "已移出白名单:$name")
    }

    /**
     * 本服在线玩家名册(逗号分隔)。
     *
     * 输出口径与 CP 侧 parsePlayerList 兼容:`在线 N 名: a, b, c`;空时 `在线 0 名:`。
     */
    private fun listOnline(): BridgeCommandResult {
        val names = Bukkit.getOnlinePlayers().map { it.name }
        return BridgeCommandResult.ok("在线 ${names.size} 名: ${names.joinToString(", ")}")
    }

    /** 本服白名单名册(逗号分隔)。 */
    private fun listWhitelist(): BridgeCommandResult {
        // 旧文本协议只能表示完整名单，不能把部分结果当作全部回传。
        val result = ServerOpsStatusReader.whitelist(readOnly = true)
        if (result.unresolvedCount > 0) {
            return BridgeCommandResult.fail("白名单中有 ${result.unresolvedCount} 个档案无法解析姓名")
        }
        return BridgeCommandResult.ok("白名单 ${result.players.size} 名: ${result.players.joinToString(", ")}")
    }

    internal companion object {

        internal fun forBridge(handler: BridgeCommandHandler, enabled: () -> Boolean): BridgeCommandHandler {
            if (enabled()) return handler
            return object : BridgeCommandHandler {
                override fun handle(command: BridgeCommand): BridgeCommandResult =
                    if (command.action == ACTION_QUERY_STATE && enabled()) {
                        handler.handle(command)
                    } else {
                        BridgeCommandResult.fail("本平台未实现治理执行")
                    }
            }
        }

        /** 超时或桥线程被中断时撤销排队中的读取。已开始的读取可自然结束，绝不打断 tick 线程。 */
        internal fun <T : Any> queryState(
            schedule: (Runnable) -> Unit,
            capture: () -> T,
            encode: (T) -> String,
            timeoutNanos: Long = TimeUnit.SECONDS.toNanos(SYNC_TIMEOUT_SECONDS),
        ): BridgeCommandResult {
            val deadline = System.nanoTime() + timeoutNanos
            val task = FutureTask<T?> { if (System.nanoTime() - deadline >= 0) null else capture() }
            return runCatching {
                schedule(task)
                val snapshot = task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                if (snapshot == null) BridgeCommandResult.fail("主线程执行超时") else BridgeCommandResult.ok(encode(snapshot))
            }.getOrElse { error ->
                task.cancel(false)
                when (error) {
                    is TimeoutException -> BridgeCommandResult.fail("主线程执行超时")
                    is InterruptedException -> {
                        Thread.currentThread().interrupt()
                        BridgeCommandResult.fail("状态查询已中断")
                    }
                    else -> BridgeCommandResult.fail("执行异常:${error.message}")
                }
            }
        }

        /** 切回主线程执行的同步等待上限(秒);须小于 Worker 侧 5s 超时,留网络余量。 */
        private const val SYNC_TIMEOUT_SECONDS = 3L

        /** 默认踢出文案(指令未带 reason 时)。 */
        private const val DEFAULT_KICK_REASON = "你已被管理员踢出"

        /** 默认封禁文案(指令未带 reason 时)。 */
        private const val DEFAULT_BAN_REASON = "你已被管理员封禁"

        private const val ACTION_KICK = "kick"
        private const val ACTION_BAN = "ban"
        private const val ACTION_UNBAN = "unban"
        private const val ACTION_WHITELIST_ADD = "whitelist_add"
        private const val ACTION_WHITELIST_REMOVE = "whitelist_remove"
        private const val ACTION_LIST = "list"
        private const val ACTION_WHITELIST_LIST = "whitelist_list"

        /** 全量服务器状态按需查询动作:采集本子服内部状态 JSON 回传(与 Worker 侧 pluginActionQueryState 约定一致)。 */
        private const val ACTION_QUERY_STATE = "query_state"
    }
}
