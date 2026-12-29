package top.wcpe.mc.plugin.serverprobe.bukkit.mcp

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.AsyncPlayerChatEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import taboolib.common.platform.Platform
import taboolib.common.platform.PlatformSide
import taboolib.common.platform.function.submit
import taboolib.platform.submitAtEntity
import top.wcpe.mc.plugin.serverprobe.core.mcp.BoundedEventRing
import top.wcpe.mc.plugin.serverprobe.core.mcp.InventorySummary
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlayerActivityEvent
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlayerDiagnosticsProvider
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlayerLookupRequest
import top.wcpe.mc.plugin.serverprobe.core.mcp.PlayerLookupResult
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import top.wcpe.taboolib.ioc.annotation.PostConstruct
import top.wcpe.taboolib.ioc.annotation.PreDestroy
import top.wcpe.taboolib.ioc.annotation.Service
import java.util.UUID

/**
 * Bukkit 在线玩家诊断实现。
 *
 * - 全局线程周期枚举在线玩家，由 [PlayerDiagnosticsRefresh] 分批在各玩家归属线程上读取摘要。
 * - 背包摘要仅 Material/数量/槽位，**不读 NBT**（隐私与开销）。
 * - 事件时间线来自 [PlayerJoinEvent]/[PlayerQuitEvent]/[AsyncPlayerChatEvent]/[PlayerChangedWorldEvent]，
 *   写入有界环形缓冲 [BoundedEventRing]，按玩家 UUID 过滤。
 * - 隐私：响应仅经 MCP 单次返回，不写日志/磁盘、不进 Prometheus/Web/历史。
 */
@Service
@PlatformSide(Platform.BUKKIT)
class BukkitPlayerDiagnosticsProvider : PlayerDiagnosticsProvider, Listener {

    private val summaries = PlayerDiagnosticsRefresh<Player>(
        nextTick = { step -> submit(delay = 1L, async = false) { step() } },
        owned = { player, read -> submitAtEntity(player, read) },
        read = { player -> if (Bukkit.getPlayer(player.uniqueId) === player) buildSummary(player) else null },
    )

    /** 最近事件环形缓冲（默认 2000）。 */
    private val eventRing = BoundedEventRing<Pair<UUID, PlayerActivityEvent>>(2000)

    private var task: taboolib.common.platform.service.PlatformExecutor.PlatformTask? = null

    @PostConstruct
    fun register() {
        if (Platform.CURRENT != Platform.BUKKIT) return
        // 主线程限频采样：默认与 world.sample-period-ticks 一致（约 30 秒）
        task = submit(period = 600L, async = false) {
            runCatching { refresh() }.onFailure { ProbeLogger.error("玩家诊断缓存刷新失败", it) }
        }
        // 事件监听：经 Bukkit 注册（需插件实例）；@PostConstruct 可能早于插件 enable，
        // 失败则延迟重试（最多 RETRY_TIMES 次），避免 recentActivity 永久缺失。
        registerListenerWithRetry()
        ProbeLogger.info("玩家诊断提供者已注册")
    }

    /** 注册玩家事件监听；插件实例未就绪时按 20 tick 间隔重试。 */
    private fun registerListenerWithRetry(attempt: Int = 0) {
        val ok = runCatching {
            val plugin = requireNotNull(Bukkit.getPluginManager().getPlugin(PLUGIN_NAME)) { "未找到 ServerProbe 插件实例" }
            Bukkit.getPluginManager().registerEvents(this, plugin)
            true
        }.getOrDefault(false)
        if (ok) return
        if (attempt < MAX_LISTENER_RETRY) {
            submit(delay = LISTENER_RETRY_DELAY_TICKS, async = false) {
                registerListenerWithRetry(attempt + 1)
            }
        } else {
            ProbeLogger.warn("玩家诊断事件监听注册失败（已重试 ${MAX_LISTENER_RETRY} 次），recentActivity 将不可用")
        }
    }

    @PreDestroy
    fun shutdown() {
        summaries.stop()
        task?.cancel()
    }

    override fun lookup(request: PlayerLookupRequest): PlayerLookupResult? {
        val cache = summaries.cache
        val key = request.name?.lowercase() ?: cache.values.firstOrNull { it.uuid == request.uuid.toString() }?.name?.lowercase()
            ?: return PlayerLookupResult(request.name ?: "", request.uuid?.toString() ?: "", online = false, reason = "玩家不在线")
        val cached = cache[key]
            ?: return PlayerLookupResult(request.name ?: "", request.uuid?.toString() ?: "", online = false, reason = "玩家数据未就绪，稍后重试")
        // 仅查询时过滤时间线，采样时不逐玩家遍历整个事件缓冲。
        val uuid = UUID.fromString(cached.uuid)
        return cached.copy(recentActivity = eventRing.recent(MAX_ACTIVITY) { it.first == uuid }.map { it.second })
    }

    /** 全局线程只读取名单。普通 Bukkit 由 submitAtEntity 在主线程直接执行每一批。 */
    private fun refresh() {
        val players = Bukkit.getOnlinePlayers()
        summaries.refresh(players)
        if (players.size > PlayerDiagnosticsRefresh.PLAYER_LIMIT) ProbeLogger.debug("玩家诊断缓存已达单周期上限，已截断")
    }

    private fun buildSummary(player: Player): PlayerLookupResult? = runCatching {
        val location = player.location
        val inventory = player.inventory
        PlayerLookupResult(
            name = player.name,
            uuid = player.uniqueId.toString(),
            online = true,
            world = location.world?.name,
            location = linkedMapOf(
                "x" to location.x, "y" to location.y, "z" to location.z,
                "yaw" to location.yaw.toDouble(), "pitch" to location.pitch.toDouble(),
            ),
            gameMode = player.gameMode.name,
            ping = runCatching { player.ping }.getOrNull()?.takeIf { it >= 0 },
            health = player.health.toDouble(),
            foodLevel = player.foodLevel,
            saturation = player.saturation.toDouble(),
            xpLevel = player.level,
            inventory = inventory.contents.mapIndexedNotNull { slot, item ->
                item?.let { InventorySummary(it.type.name, it.amount, slot) }
            }.takeIf { it.isNotEmpty() },
            enderChest = player.enderChest.contents.mapIndexedNotNull { slot, item ->
                item?.let { InventorySummary(it.type.name, it.amount, slot) }
            }.takeIf { it.isNotEmpty() },
            // 旧版没有 getItemInMainHand，按当前选中的快捷栏槽位读取主手。
            // `helmet` 等属性在空槽位可能返回 ItemStack(AIR)，
            // 直接 `?.let` 会把「空气」当成一件装备报出去（实测 slot=4 material=AIR amount=0）。
            // 这里统一按「有数量且非空气」过滤，与 contents 的口径保持一致。
            equipment = listOfNotNull(
                inventory.helmet?.takeIf { it.isUsable() }?.let { InventorySummary(it.type.name, it.amount, 0) },
                inventory.chestplate?.takeIf { it.isUsable() }?.let { InventorySummary(it.type.name, it.amount, 1) },
                inventory.leggings?.takeIf { it.isUsable() }?.let { InventorySummary(it.type.name, it.amount, 2) },
                inventory.boots?.takeIf { it.isUsable() }?.let { InventorySummary(it.type.name, it.amount, 3) },
                inventory.getItem(inventory.heldItemSlot)?.takeIf { it.isUsable() }?.let { InventorySummary(it.type.name, it.amount, 4) },
            ).takeIf { it.isNotEmpty() },
            chunk = linkedMapOf("x" to (location.blockX shr 4), "z" to (location.blockZ shr 4)),
        )
    }.getOrNull()

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        record(event.player.uniqueId, "join", event.player.name)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        summaries.quit(event.player, event.player.name)
        record(event.player.uniqueId, "quit", event.player.name)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChat(event: AsyncPlayerChatEvent) {
        record(event.player.uniqueId, "chat", event.message.take(64))
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChangedWorld(event: PlayerChangedWorldEvent) {
        record(event.player.uniqueId, "world", event.player.world.name)
    }

    private fun record(uuid: UUID, type: String, detail: String?) {
        eventRing.add(uuid to PlayerActivityEvent(type, System.currentTimeMillis(), detail))
    }

    private companion object {
        const val MAX_ACTIVITY = 20
        const val PLUGIN_NAME = "ServerProbe"
        /** 事件监听注册重试上限（20 tick 间隔）。 */
        const val MAX_LISTENER_RETRY = 10
        /** 事件监听注册重试间隔（tick；20 tick = 1 秒）。 */
        const val LISTENER_RETRY_DELAY_TICKS = 20L
    }
}

/**
 * 该 ItemStack 是否代表「真的有一件物品」。
 *
 * Bukkit 的空槽位约定是 `Material.AIR` 且 `amount == 0`，但 `inventory.helmet` /
 * `itemInMainHand` 这类属性在空槽时返回的仍是 `ItemStack` 实例（不是 null），
 * 因此必须显式判空，否则会把「空气」当成装备上报。
 */
private fun org.bukkit.inventory.ItemStack.isUsable(): Boolean =
    amount > 0 && type != org.bukkit.Material.AIR
