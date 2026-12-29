package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops

import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionRequest
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionResult
import top.wcpe.mc.plugin.serverprobe.api.bridge.ActionSpec
import top.wcpe.mc.plugin.serverprobe.api.bridge.BusinessHost
import top.wcpe.mc.plugin.serverprobe.api.bridge.BusinessProvider
import top.wcpe.mc.plugin.serverprobe.api.bridge.DomainManifest
import top.wcpe.mc.plugin.serverprobe.api.bridge.ProviderHealth
import top.wcpe.mc.plugin.serverprobe.api.bridge.RiskLevel
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.BukkitBridgeCommandHandler
import top.wcpe.mc.plugin.serverprobe.core.bridge.BridgeCommandRegistry
import top.wcpe.mc.plugin.serverprobe.core.config.ProbeConfig
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.Inject
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.Service
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigSetResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ServerOpsConfigStore
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFailure
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsFoliaPolicy
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsMainThread
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsPayload
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsJson
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ServerOpsExtras
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ServerOpsIntrospect
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ServerOpsRuntimeReader
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ServerOpsStatusReader
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsRuntimeSettings
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.SetOutcome
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsWorldDistance
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsWorldSettings
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl

/**
 * `serverops` 业务域：服务器状态查询 + Bukkit/Spigot/Paper 配置增删改查。
 *
 * ## 为什么它属于「平台能力」而不是第三方业务集成
 *
 * ADR-0030 删掉的是「直接依赖第三方业务插件 API、把金额/物品语义写进探针」的内置集成。
 * 这里操作的全部是 **Bukkit 自身**的数据与配置（在线玩家、世界、gamerule、白名单、
 * `server.properties` / `spigot.yml` / Paper 配置），不引入任何第三方坐标——与
 * [top.wcpe.mc.plugin.serverprobe.bukkit.bridge.BukkitInventoryBusinessProvider] 同属
 * 「平台能力对外出口」。
 *
 * ## 两类动作，生效语义不同
 *
 * | 动作 | 载体 | 生效 |
 * |---|---|---|
 * | `gamerule.set` / `world.update` / `whitelist.update` / `player.action` | Bukkit API | 立即 |
 * | `config.set` / `config.unset` | 磁盘文件 | 重启后 |
 *
 * 回执里如实带 `applies`，不让面板把「改了文件」说成「已经生效」。
 *
 * ## 线程
 *
 * 桥在独立线程池调 [dispatch]；凡触碰 Bukkit API 的分支统一经 [ServerOpsMainThread]
 * 切回主线程，文件读写则留在当前线程（不与 tick 抢主线程）。
 */
@Service
@PlatformSide(Platform.BUKKIT)
class ServerOpsBusinessProvider : BusinessProvider {

    /** 业务桥句柄；注册在 [register] 里完成。 */
    @Inject
    lateinit var businessHost: BusinessHost

    /** 面板增删白名单走原有治理入口，不能从只读查询推断已获写权限。 */
    @Inject
    lateinit var commandRegistry: BridgeCommandRegistry

    internal val whitelistReadOnly: Boolean
        get() = !ServerOpsFoliaPolicy.canWrite(ACTION_WHITELIST_UPDATE) ||
            !::commandRegistry.isInitialized || commandRegistry.handler !is BukkitBridgeCommandHandler

    /** 依赖注入完成后做平台门并自注册（与既有 Provider 同一范式）。 */
    @PostConstruct
    fun register() {
        if (Platform.CURRENT != Platform.BUKKIT) return
        // 不再用 `ProbeConfig.bridgeEnabled()` 提前返回：托管模式下桥梁由身份文件驱动，
        // 而该方法在 IoC 注入阶段（配置尚未加载完）可能读到 false，导致整个域静默不注册。
        // 直接 register：探针不可用时它返回失效句柄，不会抛；可用时立即生效。
        runCatching { businessHost.register(this) }
            .onSuccess { handle ->
                ProbeLogger.info("服务器运维域已注册:domain=$DOMAIN,active=${handle.getActive()}")
            }
            .onFailure { ProbeLogger.error("服务器运维域注册失败", it) }
    }

    override fun domain(): String = DOMAIN

    override fun manifest(): DomainManifest = DomainManifest.of(
        DOMAIN,
        "服务器运维",
        "读取服务器/世界/玩家状态，并通过 Bukkit API 与配置文件管理 Spigot/Paper/Bukkit 设置",
        actions(),
        mapOf(
            "source" to "bukkit-api",
            "configScope" to configStore.files.joinToString(",") { it.id },
            "writeApplies" to "server.properties/spigot.yml/bukkit.yml/paper-*.yml 重启生效；gamerule/world/whitelist/player 立即生效",
            "writeGate" to "写动作默认关闭；须在本机 config.yml 显式开启 serverops.write-enabled，控制台执行另需 serverops.command-execute-enabled",
            "foliaSupport" to "Folia 上仅开放全局状态与文件类动作；访问 region 私有状态的动作返回 UNSUPPORTED（region 调度未适配）",
        ),
    )

    @Suppress("TooGenericExceptionCaught")
    // 桥约定 Provider 绝不把异常抛出去；任何 Throwable 都必须转成失败回执。
    override fun dispatch(request: ActionRequest): ActionResult = try {
        ActionResult.ok(ServerOpsJson.encode(handle(request.action, request.payloadJson)))
    } catch (failure: ServerOpsFailure) {
        // 结构化诊断（如超时回执里的 operationId）走 metadata 通道，面板不必解析中文文本。
        ActionResult(false, "", failure.code, failure.message, failure.metadata)
    } catch (error: Throwable) {
        // 桥会把异常兜成失败回执，但那会丢掉可读原因；这里先自己转成失败。
        ActionResult.fail("INTERNAL_ERROR", error.message ?: error.javaClass.simpleName)
    }

    override fun health(): ProviderHealth = ProviderHealth.available()

    /** 按动作名分派；读写分两张表，避免单函数分支过多。 */
    private fun handle(action: String, payloadJson: String): Any? {
        val payload = ServerOpsPayload.parse(payloadJson)
        return when {
            READ_ACTIONS.contains(action) -> {
                ServerOpsFoliaPolicy.checkRead(action)
                readAction(action, payload)
            }
            WRITE_ACTIONS.contains(action) -> {
                ServerOpsFoliaPolicy.checkWrite(action)
                writeAction(action, payload)
            }
            else -> throw ServerOpsFailure.invalid("未知动作：$action")
        }
    }

    /*
     * 读动作分派表：动作名 → 执行体。表驱动替代长 when 链（issue #74），
     * 每个执行体只关心自己的参数提取与调用，新增动作在此登记一行即可。
     * 无参读动作忽略 payload 形参；表在首次分派时构建一次，执行体本身无状态。
     */
    private val readActions: Map<String, (top.wcpe.mc.plugin.serverprobe.core.json.JsonObject) -> Any?> by lazy {
        mapOf(
            ACTION_STATUS to { ServerOpsMainThread.call("读取服务器状态") { ServerOpsStatusReader.status() } },
            ACTION_STATE to { ServerOpsMainThread.call("读取全量运行态") { ServerOpsRuntimeReader.state() } },
            ACTION_SETTINGS to { ServerOpsMainThread.call("读取运行中设置") { ServerOpsRuntimeSettings.list() } },
            ACTION_PLAYER_DETAIL to { payload ->
                ServerOpsMainThread.call("读取玩家详情") {
                    ServerOpsRuntimeReader.playerDetail(ServerOpsPayload.requireString(payload, "player"))
                }
            },
            ACTION_PLAYERS to { ServerOpsMainThread.call("读取在线玩家") { ServerOpsStatusReader.players() } },
            ACTION_GAMERULES to { ServerOpsMainThread.call("读取游戏规则") { ServerOpsStatusReader.gamerules() } },
            ACTION_WHITELIST to {
                ServerOpsMainThread.call("读取白名单") { ServerOpsStatusReader.whitelist(whitelistReadOnly) }
            },
            ACTION_CONFIG_CATALOG to { configStore.catalog() },
            ACTION_CONFIG_READ to { payload ->
                configStore.read(ServerOpsPayload.requireString(payload, "file"))
            },
            ACTION_CHUNK_HEAT to { payload ->
                ServerOpsMainThread.call("统计区块实体密度") {
                    ServerOpsExtras.chunkHeat(
                        ServerOpsPayload.optionalString(payload, "world"),
                        ServerOpsPayload.optionalInt(payload, "limit", 1, 5000) ?: 50,
                    )
                }
            },
            ACTION_TICK_SAMPLES to { payload ->
                ServerOpsMainThread.call("读取 tick 耗时采样") {
                    ServerOpsExtras.tickSamples(ServerOpsPayload.optionalInt(payload, "limit", 1, 2400) ?: 200)
                }
            },
            ACTION_SCOREBOARD to { ServerOpsIntrospect.scoreboard() },
            ACTION_SCHEDULER_TASKS to { ServerOpsIntrospect.schedulerTasks() },
            ACTION_PLUGIN_DETAIL to { payload ->
                ServerOpsIntrospect.pluginDetail(ServerOpsPayload.requireString(payload, "plugin"))
            },
            ACTION_WORLD_DETAIL to { payload ->
                ServerOpsIntrospect.worldDetail(ServerOpsPayload.requireString(payload, "world"))
            },
            ACTION_ENTITY_DETAIL to { payload ->
                ServerOpsIntrospect.entityDetail(
                    ServerOpsPayload.optionalString(payload, "world"),
                    ServerOpsPayload.optionalString(payload, "type"),
                    ServerOpsPayload.optionalInt(payload, "chunkX", -30_000_000, 30_000_000),
                    ServerOpsPayload.optionalInt(payload, "chunkZ", -30_000_000, 30_000_000),
                    ServerOpsPayload.optionalInt(payload, "limit", 1, 200) ?: 40,
                )
            },
            ACTION_PLUGIN_HEALTH to { ServerOpsIntrospect.pluginHealth() },
            ACTION_OPERATION_STATUS to { payload ->
                ServerOpsMainThread.operationStatus(ServerOpsPayload.requireString(payload, "id"))
            },
        )
    }

    private fun readAction(action: String, payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any? =
        readActions[action]?.invoke(payload)
            ?: ServerOpsAdminDispatch.read(action)
            ?: throw ServerOpsFailure.invalid("未知读动作：$action")

    private fun writeAction(action: String, payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any? {
        if (!ProbeConfig.serverOpsWriteEnabled()) {
            throw ServerOpsFailure.unsupported("serverops 写动作未启用：请在实例 config.yml 显式设置 serverops.write-enabled=true")
        }
        if (action == ACTION_COMMAND_EXECUTE && !ProbeConfig.serverOpsCommandExecuteEnabled()) {
            throw ServerOpsFailure.unsupported("控制台执行未启用：请显式设置 serverops.command-execute-enabled=true")
        }
        return writeActionEnabled(action, payload)
    }

    private fun writeActionEnabled(action: String, payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): Any? =
        when (action) {
            ACTION_SETTING_SET -> settingSet(payload)
            ACTION_CONFIG_SET -> configSet(payload)
            ACTION_CONFIG_UNSET -> configStore.unset(
                ServerOpsPayload.requireString(payload, "file"),
                ServerOpsPayload.requireString(payload, "key"),
            )
            ACTION_GAMERULE_SET -> gameruleSet(payload)
            ACTION_WORLD_UPDATE -> worldUpdate(payload)
            ACTION_WHITELIST_UPDATE -> whitelistUpdate(payload)
            ACTION_PLAYER_ACTION -> playerAction(payload)
            ACTION_WORLD_VIEWDISTANCE -> ServerOpsWorldDistance.setViewDistanceAction(
                ServerOpsPayload.requireString(payload, "world"),
                ServerOpsPayload.optionalInt(payload, "distance", 2, 32)
                    ?: throw ServerOpsFailure.invalid("缺少参数 distance"),
            )
            else -> ServerOpsAdminDispatch.write(action, payload)
                ?: throw ServerOpsFailure.invalid("未知写动作：$action")
        }

    private fun configSet(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): ConfigSetResult {
        val file = ServerOpsPayload.requireString(payload, "file")
        val key = ServerOpsPayload.requireString(payload, "key")
        if (!payload.contains("value")) throw ServerOpsFailure.invalid("缺少参数 value")
        val raw = payload.getBoolean("raw", false)
        return configStore.set(file, key, payload.getRaw("value"), raw)
    }

    /** 修改一条运行中设置（立即生效）。 */
    private fun settingSet(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): SetOutcome {
        val key = ServerOpsPayload.requireString(payload, "key")
        if (!payload.contains("value")) throw ServerOpsFailure.invalid("缺少参数 value")
        val value = payload.getRaw("value")?.toString().orEmpty()
        return ServerOpsMainThread.call("修改运行设置") { ServerOpsRuntimeSettings.set(key, value) }
    }

    private fun gameruleSet(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): ServerOpsControl.GameruleSetReceipt {
        val rule = ServerOpsPayload.requireString(payload, "rule")
        val value = ServerOpsPayload.requireString(payload, "value")
        val world = ServerOpsPayload.optionalString(payload, "world")
        return ServerOpsMainThread.call("设置游戏规则") { ServerOpsControl.setGamerule(world, rule, value) }
    }

    private fun worldUpdate(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): ServerOpsControl.WorldUpdateReceipt {
        val world = ServerOpsPayload.requireString(payload, "world")
        val difficulty = ServerOpsPayload.optionalString(payload, "difficulty")
        val pvp = ServerOpsPayload.optionalBoolean(payload, "pvp")
        val autoSave = ServerOpsPayload.optionalBoolean(payload, "autoSave")
        val time = ServerOpsPayload.optionalString(payload, "time")
        val weather = ServerOpsPayload.optionalString(payload, "weather")
        val update = ServerOpsControl.WorldUpdate(
            world = world,
            difficulty = difficulty,
            pvp = pvp,
            autoSave = autoSave,
            time = time,
            weather = weather,
        )
        return ServerOpsMainThread.call("调整世界参数") { ServerOpsControl.updateWorld(update) }
    }

    private fun whitelistUpdate(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): ServerOpsControl.WhitelistReceipt {
        val action = ServerOpsPayload.requireString(payload, "action")
        val player = ServerOpsPayload.optionalString(payload, "player")
        // 档案解析（可能阻塞网络 IO）与主线程变更作为一个整体被跟踪：
        // 解析在工作线程完成不进主线程；总耗时超过等待预算时回执带操作号，
        // 不会出现面板已失败、写入稍后仍落账却无法对账的状态。
        return ServerOpsMainThread.trackedCall("调整白名单") {
            val preResolved = if (player != null && action.lowercase() in listOf("add", "remove")) {
                org.bukkit.Bukkit.getOfflinePlayer(player)
            } else {
                null
            }
            ServerOpsMainThread.callWithinTracked { ServerOpsControl.updateWhitelist(action, player, preResolved) }
        }
    }

    private fun playerAction(payload: top.wcpe.mc.plugin.serverprobe.core.json.JsonObject): ServerOpsControl.PlayerActionReceipt {
        val action = ServerOpsPayload.requireString(payload, "action")
        val player = ServerOpsPayload.requireString(payload, "player")
        val reason = ServerOpsPayload.optionalString(payload, "reason").orEmpty()
        return ServerOpsMainThread.call("玩家治理") { ServerOpsControl.playerAction(action, player, reason) }
    }

    /**
     * 清单按平台过滤，避免在 Folia 上公布需要访问区域私有状态的动作。
     * 桥会缓存清单指纹，运行期写入开关仍只在派发时检查。
     */
    private fun actions(): List<ActionSpec> = allActions().filter { spec ->
        when (spec.risk) {
            RiskLevel.READ -> ServerOpsFoliaPolicy.canRead(spec.name)
            else -> ServerOpsFoliaPolicy.canWrite(spec.name)
        }
    }

    private fun allActions(): List<ActionSpec> = listOf(
        ActionSpec.read(ACTION_STATUS, "服务器总览：版本、在线、TPS/MSPT、内存、世界、插件"),
        ActionSpec.read(ACTION_STATE, "全量运行态：服务器/世界/玩家/插件/调度器/监听器/JVM"),
        ActionSpec.read(ACTION_SETTINGS, "运行中设置（内存里生效的值，含可编辑标记）"),
        ActionSpec.read(ACTION_PLAYER_DETAIL, "单个在线玩家的完整详情（坐标/背包/效果/网络）"),
        ActionSpec.read(ACTION_PLAYERS, "本服在线玩家明细（位置、模式、血量、延迟）"),
        ActionSpec.read(ACTION_CONFIG_CATALOG, "可管理的配置文件清单与生效时机"),
        ActionSpec.read(ACTION_CONFIG_READ, "读取某个配置文件的全部键值"),
        ActionSpec.read(ACTION_GAMERULES, "各世界游戏规则"),
        ActionSpec.read(ACTION_WHITELIST, "白名单开关与名单"),
        ActionSpec.read(ACTION_COMMANDS, "全部已注册命令（描述/用法/别名/权限/所属插件）"),
        ActionSpec.read(ACTION_HELP, "服务端帮助主题"),
        ActionSpec.read(ACTION_BANS, "玩家与 IP 封禁名单"),
        ActionSpec.read(ACTION_OPS, "管理员（OP）名单"),
        write(ACTION_SETTING_SET, "修改一条运行中设置（立即生效；不支持的服务端会明确报错）"),
        write(ACTION_CONFIG_SET, "新建或修改一个配置键（写盘，重启生效）"),
        write(ACTION_CONFIG_UNSET, "删除一个配置键（写盘，重启生效）"),
        write(ACTION_GAMERULE_SET, "设置游戏规则（立即生效）"),
        write(ACTION_WORLD_UPDATE, "调整世界难度/PVP/自动保存/时间/天气（立即生效）"),
        write(ACTION_WHITELIST_UPDATE, "白名单开关与增删（立即生效）"),
        write(ACTION_PLAYER_ACTION, "玩家治理：踢出/OP/取消OP/封禁/解封（立即生效）"),
        write(ACTION_BROADCAST, "全服广播一条消息"),
        write(ACTION_SAVE_ALL, "保存全部玩家与世界（类似 save-all）"),
        write(ACTION_TITLE, "向全服或指定玩家发标题+副标题（淡入/停留/淡出可调，单位 tick）"),
        write(ACTION_ACTIONBAR, "向全服或指定玩家发一条动作栏消息（血条上方那行）"),
        destructive(ACTION_PLAYER_ADMIN, "玩家管理：治疗/喂食/杀/清背包/模式/飞行/无敌/传送/私聊/发物品/经验/速度"),
        destructive(ACTION_COMMAND_EXECUTE, "以控制台身份执行任意命令（高危）"),
        destructive(ACTION_WORLD_CREATE, "创建新世界（环境/类型/种子）"),
        destructive(ACTION_WORLD_UNLOAD, "卸载世界（可先保存；默认世界不可卸）"),
        write(ACTION_WORLD_SAVE, "保存一个或全部世界"),
        write(ACTION_WORLD_SPAWN, "设置世界出生点"),
        write(ACTION_WORLD_BORDER, "调整世界边界（大小/中心/伤害/警告距离）"),
        destructive(ACTION_PLUGIN_TOGGLE, "启用/禁用服务端插件（不能动探针自己）"),
        ActionSpec.read(ACTION_CHUNK_HEAT, "区块实体密度：每个世界最忙的 N 片区块（用于定位实体堆积）"),
        ActionSpec.read(ACTION_TICK_SAMPLES, "近期 tick 耗时采样与 p50/p95/p99（Paper getTickTimes；无法还原顺序的构建仅返回统计值）"),
        write(ACTION_WORLD_VIEWDISTANCE, "设置世界视距（2..32，Paper 扩展；立即生效，重连后下发）"),
        ActionSpec.read(ACTION_SCOREBOARD, "计分板全貌：target/criteria/displaySlot/分数前 40 + 队伍成员"),
        ActionSpec.read(ACTION_SCHEDULER_TASKS, "调度器：按插件聚合的待执行任务数（sync/async）+ 任务样本"),
        ActionSpec.read(ACTION_PLUGIN_DETAIL, "插件详情：依赖图（含缺失依赖）/声明权限/监听器数/命令"),
        ActionSpec.read(ACTION_WORLD_DETAIL, "世界详情：生成参数/强制加载区块/高度/视距/结构注册表"),
        ActionSpec.read(ACTION_ENTITY_DETAIL, "实体详情：按世界/类型/区块统计 + 坐标/血量/AI 目标（MobGoals 需 Paper）"),
        ActionSpec.read(ACTION_PLUGIN_HEALTH, "插件体检：一次扫描全部插件的缺失依赖/禁用/API 超前/监听器过多"),
        ActionSpec.read(ACTION_OPERATION_STATUS, "查询超时后仍在执行的运维操作最终状态"),
    )

    private fun write(name: String, description: String): ActionSpec = ActionSpec.of(
        name,
        description,
        RiskLevel.WRITE,
        false,
        null,
        null,
        ERROR_CODES,
    )

    /** 高危动作：需二次确认（面板侧按风险做确认），业务桥只如实标风险。 */
    private fun destructive(name: String, description: String): ActionSpec = ActionSpec.of(
        name,
        description,
        RiskLevel.DESTRUCTIVE,
        false,
        null,
        null,
        ERROR_CODES,
    )

    companion object {
        /** 同一服务端的读写使用同一个存储实例，保证配置读改写仍按原来的锁串行执行。 */
        private val configStore by lazy {
            val directory = System.getProperty("user.dir").orEmpty().ifBlank { "." }
            ServerOpsConfigStore(java.io.File(directory))
        }

        /** 业务域名；`^[a-z0-9-]{1,32}$`。 */
        const val DOMAIN = "serverops"

        const val ACTION_STATUS = "status"
        const val ACTION_STATE = "state"
        const val ACTION_SETTINGS = "settings.runtime"
        const val ACTION_SETTING_SET = "setting.set"
        const val ACTION_PLAYER_DETAIL = "player.detail"
        const val ACTION_PLAYERS = "players"
        const val ACTION_CONFIG_CATALOG = "config.catalog"
        const val ACTION_CONFIG_READ = "config.read"
        const val ACTION_CONFIG_SET = "config.set"
        const val ACTION_CONFIG_UNSET = "config.unset"
        const val ACTION_GAMERULES = "gamerules"
        const val ACTION_GAMERULE_SET = "gamerule.set"
        const val ACTION_WORLD_UPDATE = "world.update"
        const val ACTION_WHITELIST = "whitelist"
        const val ACTION_WHITELIST_UPDATE = "whitelist.update"
        const val ACTION_PLAYER_ACTION = "player.action"
        const val ACTION_COMMANDS = "commands"
        const val ACTION_HELP = "help"
        const val ACTION_BANS = "bans"
        const val ACTION_OPS = "ops"
        const val ACTION_COMMAND_EXECUTE = "command.execute"
        const val ACTION_BROADCAST = "server.broadcast"
        const val ACTION_SAVE_ALL = "server.save"
        const val ACTION_TITLE = "server.title"
        const val ACTION_ACTIONBAR = "server.actionbar"
        const val ACTION_PLAYER_ADMIN = "player.admin"
        const val ACTION_WORLD_CREATE = "world.create"
        const val ACTION_WORLD_UNLOAD = "world.unload"
        const val ACTION_WORLD_SAVE = "world.save"
        const val ACTION_WORLD_SPAWN = "world.spawn"
        const val ACTION_WORLD_BORDER = "world.border"
        const val ACTION_PLUGIN_TOGGLE = "plugin.toggle"
        const val ACTION_CHUNK_HEAT = "chunk.heat"
        const val ACTION_TICK_SAMPLES = "tick.samples"
        const val ACTION_WORLD_VIEWDISTANCE = "world.viewdistance"
        // API 拆透系列（只读诊断）
        const val ACTION_SCOREBOARD = "scoreboard.read"
        const val ACTION_SCHEDULER_TASKS = "scheduler.tasks"
        const val ACTION_PLUGIN_DETAIL = "plugin.detail"
        const val ACTION_WORLD_DETAIL = "world.detail"
        const val ACTION_ENTITY_DETAIL = "entity.detail"
        const val ACTION_PLUGIN_HEALTH = "plugin.health"
        const val ACTION_OPERATION_STATUS = "operation.status"

        /** 读/写动作分表（分派用，顺序无关）。 */
        private val READ_ACTIONS: Set<String> = linkedSetOf(
            ACTION_STATUS, ACTION_STATE, ACTION_SETTINGS, ACTION_PLAYER_DETAIL, ACTION_PLAYERS,
            ACTION_GAMERULES, ACTION_WHITELIST, ACTION_CONFIG_CATALOG, ACTION_CONFIG_READ,
            ACTION_COMMANDS, ACTION_HELP, ACTION_BANS, ACTION_OPS,
            ACTION_CHUNK_HEAT, ACTION_TICK_SAMPLES,
            ACTION_SCOREBOARD, ACTION_SCHEDULER_TASKS, ACTION_PLUGIN_DETAIL, ACTION_WORLD_DETAIL, ACTION_ENTITY_DETAIL,
            ACTION_PLUGIN_HEALTH, ACTION_OPERATION_STATUS,
        )

        private val WRITE_ACTIONS: Set<String> = linkedSetOf(
            ACTION_SETTING_SET, ACTION_CONFIG_SET, ACTION_CONFIG_UNSET, ACTION_GAMERULE_SET,
            ACTION_WORLD_UPDATE, ACTION_WHITELIST_UPDATE, ACTION_PLAYER_ACTION,
            ACTION_COMMAND_EXECUTE, ACTION_BROADCAST, ACTION_SAVE_ALL, ACTION_PLAYER_ADMIN,
            ACTION_WORLD_CREATE, ACTION_WORLD_UNLOAD, ACTION_WORLD_SAVE, ACTION_WORLD_SPAWN,
            ACTION_WORLD_BORDER, ACTION_PLUGIN_TOGGLE,
            ACTION_WORLD_VIEWDISTANCE,
            ACTION_TITLE, ACTION_ACTIONBAR,
        )

        /** 本域可能返回的错误码（写动作在 manifest 里声明）。 */
        private val ERROR_CODES: Set<String> = linkedSetOf(
            "INVALID_PAYLOAD",
            "FILE_UNMANAGED",
            "FILE_NOT_FOUND",
            "KEY_NOT_FOUND",
            "UNSUPPORTED",
            "SETTING_NOT_EDITABLE",
            "WORLD_EXISTS",
            "WORLD_IN_USE",
            "WORLD_CREATE_FAILED",
            "WORLD_UNLOAD_FAILED",
            "SERVER_BUSY",
            "OPERATION_IN_PROGRESS",
            "COMMAND_FAILED",
            "INTERNAL_ERROR",
        )
    }
}
