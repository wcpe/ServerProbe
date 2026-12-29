package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigCatalogResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigFileInfo
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigReadResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigSetResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ConfigUnsetResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config.ServerOpsConfigStore.ManagedFile
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core.ServerOpsOperations.StatusSnapshot
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ChunkFilter
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ChunkHeatEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ChunkHeatResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ChunkHeatWorld
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ClassloaderEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ClassloaderSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.EntityDetailResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.EntitySampleEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.GamerulesResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.GcCollectorInfo
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.JvmSnapshot
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ListenerPluginCount
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ListenersSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.MemoryPoolInfo
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ObjectiveScoreEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PlayersResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginDetailResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginHealthIssue
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginHealthResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginHealthRow
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginPermissionEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PluginSummary
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.PotionEffectEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.RuntimePlayerEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.RuntimePluginEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.RuntimeServerSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.RuntimeState
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.RuntimeWorldEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.SchedulerPluginTasks
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.SchedulerSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.SchedulerTaskSample
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.SchedulerTasksResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ScoreboardObjectiveDetail
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ScoreboardObjectiveEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ScoreboardReadResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ScoreboardSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ScoreboardTeamDetail
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.ScoreboardTeamEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.SectionError
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.SpawnPointEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.StatusJvmSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.StatusPlayerEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.StatusResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.StatusServerSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.TickSamplesResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.TickSection
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.TypeCount
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WhitelistResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WorldBorderEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WorldDetailResult
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WorldDetailSpawn
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WorldGamerules
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read.WorldSummary
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.GameruleReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsRuntimeSettings.RuntimeSettingsReport
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsRuntimeSettings.WorldSettingsGroup
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsSettingEntry
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.ServerOpsWorldDistance.ViewDistanceReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings.SetReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsCommandCenter.CommandDescription
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsCommandCenter.CommandListSnapshot
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsCommandCenter.ExecuteReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsCommandCenter.HelpSnapshot
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsCommandCenter.HelpTopic
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl.GameruleSetReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl.PlayerActionReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl.WhitelistReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl.WorldUpdate
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsControl.WorldUpdateReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsMessaging.ActionBarReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsMessaging.TitleReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsPlayerAdmin.AdminReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsServerAdmin.BanListSnapshot
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsServerAdmin.BroadcastReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsServerAdmin.OperatorListSnapshot
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsServerAdmin.PluginToggleReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsServerAdmin.SaveAllReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.BorderReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.BorderUpdate
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.SaveAllWorldsReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.SaveWorldReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.SpawnBlock
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.SpawnPoint
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.SpawnReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.UnloadReceipt
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.write.ServerOpsWorldAdmin.WorldEntry
import top.wcpe.mc.plugin.serverprobe.core.json.Json

/**
 * serverops 动作回执的生产编码边界。
 *
 * 所有响应数据类在这里显式展开为字面键 Map，再交给全项目统一的 [Json.encode]。
 * 不使用反射枚举字段，也不经过配置节路径语义；因此权限名、游戏规则名里的点号
 * 始终按 JSON 对象字面键保留。新增回执类型必须登记显式 writer，缺失时直接失败，
 * 不允许静默退回会改写键结构的序列化路径。
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object ServerOpsJson {

    fun encode(value: Any?): String = Json.encode(literalize(value))

    // org.bukkit.NamespacedKey 在 1.11 才加入 API：Spigot 1.8.8 上 is 检查会直接
    // 触发 NoClassDefFoundError，连最普通的回执都编不出来。加载期一次性探测并缓存，
    // 缺失时跳过该分支（1.8 上本来也不会产生这类值）。
    private val namespacedKeyType: Class<*>? = runCatching { Class.forName("org.bukkit.NamespacedKey") }.getOrNull()

    private fun literalize(value: Any?): Any? {
        if (value != null && namespacedKeyType?.isInstance(value) == true) return value.toString()
        return literalizeValue(value)
    }

    private fun literalizeValue(value: Any?): Any? = when (value) {
        null, is String, is Number, is Boolean -> value
        is Enum<*> -> value.name
        is Map<*, *> -> {
            val result = LinkedHashMap<String, Any?>(value.size)
            for ((key, item) in value) result[key.toString()] = literalize(item)
            result
        }
        is Collection<*> -> value.map(::literalize)
        is Array<*> -> value.map(::literalize)
        else -> literalizeDataObject(value)
    }

    private fun literalizeDataObject(value: Any): Any {
        val writer = wireWriters[value.javaClass]
            ?: throw IllegalArgumentException("serverops 回执类型未登记显式序列化器：" + value.javaClass.name)
        return writer(value)
    }

    private val wireWriters: Map<Class<*>, (Any) -> Map<String, Any?>> = mapOf(
        wireEntry(::wireConfigCatalogResult),
        wireEntry(::wireConfigEntry),
        wireEntry(::wireConfigFileInfo),
        wireEntry(::wireConfigReadResult),
        wireEntry(::wireConfigSetResult),
        wireEntry(::wireConfigUnsetResult),
        wireEntry(::wireManagedFile),
        wireEntry(::wireStatusSnapshot),
        wireEntry(::wireChunkFilter),
        wireEntry(::wireChunkHeatEntry),
        wireEntry(::wireChunkHeatResult),
        wireEntry(::wireChunkHeatWorld),
        wireEntry(::wireClassloaderEntry),
        wireEntry(::wireClassloaderSection),
        wireEntry(::wireEntityDetailResult),
        wireEntry(::wireEntitySampleEntry),
        wireEntry(::wireGamerulesResult),
        wireEntry(::wireGcCollectorInfo),
        wireEntry(::wireJvmSnapshot),
        wireEntry(::wireListenerPluginCount),
        wireEntry(::wireListenersSection),
        wireEntry(::wireMemoryPoolInfo),
        wireEntry(::wireObjectiveScoreEntry),
        wireEntry(::wirePlayersResult),
        wireEntry(::wirePluginDetailResult),
        wireEntry(::wirePluginHealthIssue),
        wireEntry(::wirePluginHealthResult),
        wireEntry(::wirePluginHealthRow),
        wireEntry(::wirePluginPermissionEntry),
        wireEntry(::wirePluginSection),
        wireEntry(::wirePluginSummary),
        wireEntry(::wirePotionEffectEntry),
        wireEntry(::wireRuntimePlayerEntry),
        wireEntry(::wireRuntimePluginEntry),
        wireEntry(::wireRuntimeServerSection),
        wireEntry(::wireRuntimeState),
        wireEntry(::wireRuntimeWorldEntry),
        wireEntry(::wireSchedulerPluginTasks),
        wireEntry(::wireSchedulerSection),
        wireEntry(::wireSchedulerTaskSample),
        wireEntry(::wireSchedulerTasksResult),
        wireEntry(::wireScoreboardObjectiveDetail),
        wireEntry(::wireScoreboardObjectiveEntry),
        wireEntry(::wireScoreboardReadResult),
        wireEntry(::wireScoreboardSection),
        wireEntry(::wireScoreboardTeamDetail),
        wireEntry(::wireScoreboardTeamEntry),
        wireEntry(::wireSectionError),
        wireEntry(::wireSpawnPointEntry),
        wireEntry(::wireStatusJvmSection),
        wireEntry(::wireStatusPlayerEntry),
        wireEntry(::wireStatusResult),
        wireEntry(::wireStatusServerSection),
        wireEntry(::wireTickSamplesResult),
        wireEntry(::wireTickSection),
        wireEntry(::wireTypeCount),
        wireEntry(::wireWhitelistResult),
        wireEntry(::wireWorldBorderEntry),
        wireEntry(::wireWorldDetailResult),
        wireEntry(::wireWorldDetailSpawn),
        wireEntry(::wireWorldGamerules),
        wireEntry(::wireWorldSummary),
        wireEntry(::wireGameruleReceipt),
        wireEntry(::wireRuntimeSettingsReport),
        wireEntry(::wireWorldSettingsGroup),
        wireEntry(::wireServerOpsSettingEntry),
        wireEntry(::wireViewDistanceReceipt),
        wireEntry(::wireSetReceipt),
        wireEntry(::wireCommandDescription),
        wireEntry(::wireCommandListSnapshot),
        wireEntry(::wireExecuteReceipt),
        wireEntry(::wireHelpSnapshot),
        wireEntry(::wireHelpTopic),
        wireEntry(::wireGameruleSetReceipt),
        wireEntry(::wirePlayerActionReceipt),
        wireEntry(::wireWhitelistReceipt),
        wireEntry(::wireWorldUpdate),
        wireEntry(::wireWorldUpdateReceipt),
        wireEntry(::wireActionBarReceipt),
        wireEntry(::wireTitleReceipt),
        wireEntry(::wireAdminReceipt),
        wireEntry(::wireBanListSnapshot),
        wireEntry(::wireBroadcastReceipt),
        wireEntry(::wireOperatorListSnapshot),
        wireEntry(::wirePluginToggleReceipt),
        wireEntry(::wireSaveAllReceipt),
        wireEntry(::wireBorderReceipt),
        wireEntry(::wireBorderUpdate),
        wireEntry(::wireSaveAllWorldsReceipt),
        wireEntry(::wireSaveWorldReceipt),
        wireEntry(::wireSpawnBlock),
        wireEntry(::wireSpawnPoint),
        wireEntry(::wireSpawnReceipt),
        wireEntry(::wireUnloadReceipt),
        wireEntry(::wireWorldEntry),
    )

    private inline fun <reified T : Any> wireEntry(
        noinline writer: (T) -> Map<String, Any?>,
    ): Pair<Class<*>, (Any) -> Map<String, Any?>> =
        T::class.java to { value -> writer(value as T) }

    private fun wireConfigCatalogResult(value: ConfigCatalogResult): Map<String, Any?> = linkedMapOf(
            "files" to literalize(value.files),
    )
    private fun wireConfigEntry(value: ConfigEntry): Map<String, Any?> = linkedMapOf(
            "path" to literalize(value.path),
            "value" to literalize(value.value),
            "kind" to literalize(value.kind),
    )
    private fun wireConfigFileInfo(value: ConfigFileInfo): Map<String, Any?> = linkedMapOf(
            "file" to literalize(value.file),
            "label" to literalize(value.label),
            "relative" to literalize(value.relative),
            "format" to literalize(value.format),
            "applies" to literalize(value.applies),
            "note" to literalize(value.note),
            "exists" to literalize(value.exists),
            "sizeBytes" to literalize(value.sizeBytes),
            "modifiedAt" to literalize(value.modifiedAt),
    )
    private fun wireConfigReadResult(value: ConfigReadResult): Map<String, Any?> = linkedMapOf(
            "file" to literalize(value.file),
            "label" to literalize(value.label),
            "relative" to literalize(value.relative),
            "format" to literalize(value.format),
            "applies" to literalize(value.applies),
            "note" to literalize(value.note),
            "exists" to literalize(value.exists),
            "sizeBytes" to literalize(value.sizeBytes),
            "modifiedAt" to literalize(value.modifiedAt),
            "total" to literalize(value.total),
            "truncated" to literalize(value.truncated),
            "entries" to literalize(value.entries),
    )
    private fun wireConfigSetResult(value: ConfigSetResult): Map<String, Any?> = linkedMapOf(
            "file" to literalize(value.file),
            "key" to literalize(value.key),
            "value" to literalize(value.value),
            "created" to literalize(value.created),
            "applies" to literalize(value.applies),
            "backup" to literalize(value.backup),
    )
    private fun wireConfigUnsetResult(value: ConfigUnsetResult): Map<String, Any?> = linkedMapOf(
            "file" to literalize(value.file),
            "key" to literalize(value.key),
            "removed" to literalize(value.removed),
            "applies" to literalize(value.applies),
            "backup" to literalize(value.backup),
    )
    private fun wireManagedFile(value: ManagedFile): Map<String, Any?> = linkedMapOf(
            "id" to literalize(value.id),
            "label" to literalize(value.label),
            "relative" to literalize(value.relative),
            "format" to literalize(value.format),
            "applies" to literalize(value.applies),
            "note" to literalize(value.note),
    )
    private fun wireStatusSnapshot(value: StatusSnapshot): Map<String, Any?> = linkedMapOf(
            "id" to literalize(value.id),
            "description" to literalize(value.description),
            "status" to literalize(value.status),
            "detail" to literalize(value.detail),
            "createdAt" to literalize(value.createdAt),
            "finishedAt" to literalize(value.finishedAt),
    )
    private fun wireChunkFilter(value: ChunkFilter): Map<String, Any?> = linkedMapOf(
            "x" to literalize(value.x),
            "z" to literalize(value.z),
    )
    private fun wireChunkHeatEntry(value: ChunkHeatEntry): Map<String, Any?> = linkedMapOf(
            "x" to literalize(value.x),
            "z" to literalize(value.z),
            "entities" to literalize(value.entities),
    )
    private fun wireChunkHeatResult(value: ChunkHeatResult): Map<String, Any?> = linkedMapOf(
            "collectedAt" to literalize(value.collectedAt),
            "worlds" to literalize(value.worlds),
            "note" to literalize(value.note),
    )
    private fun wireChunkHeatWorld(value: ChunkHeatWorld): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "chunks" to literalize(value.chunks),
            "entities" to literalize(value.entities),
            "busiest" to literalize(value.busiest),
            "averagePerChunk" to literalize(value.averagePerChunk),
    )
    private fun wireClassloaderEntry(value: ClassloaderEntry): Map<String, Any?> = linkedMapOf(
            "class" to literalize(value.`class`),
            "identity" to literalize(value.identity),
    )
    private fun wireClassloaderSection(value: ClassloaderSection): Map<String, Any?> = linkedMapOf(
            "pluginCount" to literalize(value.pluginCount),
            "distinctLoaders" to literalize(value.distinctLoaders),
            "loaders" to literalize(value.loaders),
    )
    private fun wireEntityDetailResult(value: EntityDetailResult): Map<String, Any?> = linkedMapOf(
            "worlds" to literalize(value.worlds),
            "filterType" to literalize(value.filterType),
            "filterChunk" to literalize(value.filterChunk),
            "total" to literalize(value.total),
            "byType" to literalize(value.byType),
            "sample" to literalize(value.sample),
            "goalsUnsupported" to literalize(value.goalsUnsupported),
    )
    private fun wireEntitySampleEntry(value: EntitySampleEntry): Map<String, Any?> = linkedMapOf(
            "uuid" to literalize(value.uuid),
            "type" to literalize(value.type),
            "world" to literalize(value.world),
            "x" to literalize(value.x),
            "y" to literalize(value.y),
            "z" to literalize(value.z),
            "ticksLived" to literalize(value.ticksLived),
            "customName" to literalize(value.customName),
            "health" to literalize(value.health),
            "aware" to literalize(value.aware),
            "target" to literalize(value.target),
    )
    private fun wireGamerulesResult(value: GamerulesResult): Map<String, Any?> = linkedMapOf(
            "worlds" to literalize(value.worlds),
    )
    private fun wireGcCollectorInfo(value: GcCollectorInfo): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "count" to literalize(value.count),
            "timeMs" to literalize(value.timeMs),
    )
    private fun wireJvmSnapshot(value: JvmSnapshot): Map<String, Any?> = linkedMapOf(
            "javaVersion" to literalize(value.javaVersion),
            "javaVendor" to literalize(value.javaVendor),
            "vmName" to literalize(value.vmName),
            "os" to literalize(value.os),
            "availableProcessors" to literalize(value.availableProcessors),
            "systemLoadAverage" to literalize(value.systemLoadAverage),
            "heapUsedMb" to literalize(value.heapUsedMb),
            "heapCommittedMb" to literalize(value.heapCommittedMb),
            "heapMaxMb" to literalize(value.heapMaxMb),
            "threads" to literalize(value.threads),
            "peakThreads" to literalize(value.peakThreads),
            "daemonThreads" to literalize(value.daemonThreads),
            "deadlockedThreads" to literalize(value.deadlockedThreads),
            "classesLoaded" to literalize(value.classesLoaded),
            "classesTotal" to literalize(value.classesTotal),
            "classesUnloaded" to literalize(value.classesUnloaded),
            "pools" to literalize(value.pools),
            "gc" to literalize(value.gc),
    )
    private fun wireListenerPluginCount(value: ListenerPluginCount): Map<String, Any?> = linkedMapOf(
            "plugin" to literalize(value.plugin),
            "count" to literalize(value.count),
    )
    private fun wireListenersSection(value: ListenersSection): Map<String, Any?> = linkedMapOf(
            "handlerLists" to literalize(value.handlerLists),
            "scannedLists" to literalize(value.scannedLists),
            "registeredListeners" to literalize(value.registeredListeners),
            "byPlugin" to literalize(value.byPlugin),
    )
    private fun wireMemoryPoolInfo(value: MemoryPoolInfo): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "type" to literalize(value.type),
            "usedMb" to literalize(value.usedMb),
            "maxMb" to literalize(value.maxMb),
    )
    private fun wireObjectiveScoreEntry(value: ObjectiveScoreEntry): Map<String, Any?> = linkedMapOf(
            "entry" to literalize(value.entry),
            "value" to literalize(value.value),
    )
    private fun wirePlayersResult(value: PlayersResult): Map<String, Any?> = linkedMapOf(
            "total" to literalize(value.total),
            "max" to literalize(value.max),
            "players" to literalize(value.players),
    )
    private fun wirePluginDetailResult(value: PluginDetailResult): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "version" to literalize(value.version),
            "enabled" to literalize(value.enabled),
            "main" to literalize(value.main),
            "apiVersion" to literalize(value.apiVersion),
            "authors" to literalize(value.authors),
            "depends" to literalize(value.depends),
            "softDepends" to literalize(value.softDepends),
            "loadBefore" to literalize(value.loadBefore),
            "missingDepends" to literalize(value.missingDepends),
            "missingSoftDepends" to literalize(value.missingSoftDepends),
            "listeners" to literalize(value.listeners),
            "permissions" to literalize(value.permissions),
            "commands" to literalize(value.commands),
    )
    private fun wirePluginHealthIssue(value: PluginHealthIssue): Map<String, Any?> = linkedMapOf(
            "plugin" to literalize(value.plugin),
            "kind" to literalize(value.kind),
            "severity" to literalize(value.severity),
            "detail" to literalize(value.detail),
            "suggestion" to literalize(value.suggestion),
    )
    private fun wirePluginHealthResult(value: PluginHealthResult): Map<String, Any?> = linkedMapOf(
            "serverVersion" to literalize(value.serverVersion),
            "pluginCount" to literalize(value.pluginCount),
            "issueCount" to literalize(value.issueCount),
            "issues" to literalize(value.issues),
            "plugins" to literalize(value.plugins),
    )
    private fun wirePluginHealthRow(value: PluginHealthRow): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "version" to literalize(value.version),
            "enabled" to literalize(value.enabled),
            "apiVersion" to literalize(value.apiVersion),
            "listeners" to literalize(value.listeners),
            "depends" to literalize(value.depends),
            "missingDepends" to literalize(value.missingDepends),
            "missingSoftDepends" to literalize(value.missingSoftDepends),
    )
    private fun wirePluginPermissionEntry(value: PluginPermissionEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "default" to literalize(value.default),
            "children" to literalize(value.children),
    )
    private fun wirePluginSection(value: PluginSection): Map<String, Any?> = linkedMapOf(
            "total" to literalize(value.total),
            "items" to literalize(value.items),
    )
    private fun wirePluginSummary(value: PluginSummary): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "version" to literalize(value.version),
            "enabled" to literalize(value.enabled),
            "authors" to literalize(value.authors),
    )
    private fun wirePotionEffectEntry(value: PotionEffectEntry): Map<String, Any?> = linkedMapOf(
            "type" to literalize(value.type),
            "durationTicks" to literalize(value.durationTicks),
            "amplifier" to literalize(value.amplifier),
    )
    private fun wireRuntimePlayerEntry(value: RuntimePlayerEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "uuid" to literalize(value.uuid),
            "world" to literalize(value.world),
            "x" to literalize(value.x),
            "y" to literalize(value.y),
            "z" to literalize(value.z),
            "yaw" to literalize(value.yaw),
            "pitch" to literalize(value.pitch),
            "gamemode" to literalize(value.gamemode),
            "flying" to literalize(value.flying),
            "allowFlight" to literalize(value.allowFlight),
            "health" to literalize(value.health),
            "food" to literalize(value.food),
            "saturation" to literalize(value.saturation),
            "level" to literalize(value.level),
            "exp" to literalize(value.exp),
            "ping" to literalize(value.ping),
            "address" to literalize(value.address),
            "op" to literalize(value.op),
            "whitelisted" to literalize(value.whitelisted),
            "firstPlayed" to literalize(value.firstPlayed),
            "lastPlayed" to literalize(value.lastPlayed),
            "walkSpeed" to literalize(value.walkSpeed),
            "flySpeed" to literalize(value.flySpeed),
            "invulnerable" to literalize(value.invulnerable),
            "sneaking" to literalize(value.sneaking),
            "sprinting" to literalize(value.sprinting),
            "sleeping" to literalize(value.sleeping),
            "team" to literalize(value.team),
            "locale" to literalize(value.locale),
            "clientBrand" to literalize(value.clientBrand),
            "effects" to literalize(value.effects),
            "inventoryItems" to literalize(value.inventoryItems),
    )
    private fun wireRuntimePluginEntry(value: RuntimePluginEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "version" to literalize(value.version),
            "enabled" to literalize(value.enabled),
            "authors" to literalize(value.authors),
            "main" to literalize(value.main),
            "apiVersion" to literalize(value.apiVersion),
            "depends" to literalize(value.depends),
            "softDepends" to literalize(value.softDepends),
            "commands" to literalize(value.commands),
    )
    private fun wireRuntimeServerSection(value: RuntimeServerSection): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "version" to literalize(value.version),
            "bukkitVersion" to literalize(value.bukkitVersion),
            "motd" to literalize(value.motd),
            "port" to literalize(value.port),
            "ip" to literalize(value.ip),
            "onlinePlayers" to literalize(value.onlinePlayers),
            "maxPlayers" to literalize(value.maxPlayers),
            "onlineMode" to literalize(value.onlineMode),
            "whitelist" to literalize(value.whitelist),
            "defaultGamemode" to literalize(value.defaultGamemode),
            "viewDistance" to literalize(value.viewDistance),
            "simulationDistance" to literalize(value.simulationDistance),
            "idleTimeout" to literalize(value.idleTimeout),
            "allowNether" to literalize(value.allowNether),
            "allowEnd" to literalize(value.allowEnd),
            "connectionThrottle" to literalize(value.connectionThrottle),
            "spawnRadius" to literalize(value.spawnRadius),
            "uptimeMs" to literalize(value.uptimeMs),
            "hasWhitelistPermission" to literalize(value.hasWhitelistPermission),
    )
    private fun wireRuntimeState(value: RuntimeState): Map<String, Any?> = linkedMapOf(
            "collectedAt" to literalize(value.collectedAt),
            "server" to literalize(value.server),
            "tick" to literalize(value.tick),
            "jvm" to literalize(value.jvm),
            "worlds" to literalize(value.worlds),
            "players" to literalize(value.players),
            "plugins" to literalize(value.plugins),
            "scheduler" to literalize(value.scheduler),
            "listeners" to literalize(value.listeners),
            "classloader" to literalize(value.classloader),
            "scoreboard" to literalize(value.scoreboard),
    )
    private fun wireRuntimeWorldEntry(value: RuntimeWorldEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "uuid" to literalize(value.uuid),
            "environment" to literalize(value.environment),
            "difficulty" to literalize(value.difficulty),
            "pvp" to literalize(value.pvp),
            "autoSave" to literalize(value.autoSave),
            "allowMonsters" to literalize(value.allowMonsters),
            "allowAnimals" to literalize(value.allowAnimals),
            "keepSpawnInMemory" to literalize(value.keepSpawnInMemory),
            "time" to literalize(value.time),
            "fullTime" to literalize(value.fullTime),
            "storm" to literalize(value.storm),
            "thundering" to literalize(value.thundering),
            "seed" to literalize(value.seed),
            "minHeight" to literalize(value.minHeight),
            "maxHeight" to literalize(value.maxHeight),
            "players" to literalize(value.players),
            "loadedChunks" to literalize(value.loadedChunks),
            "tickingChunks" to literalize(value.tickingChunks),
            "residentChunks" to literalize(value.residentChunks),
            "entities" to literalize(value.entities),
            "tileEntities" to literalize(value.tileEntities),
            "entityTypes" to literalize(value.entityTypes),
            "tileEntityTypes" to literalize(value.tileEntityTypes),
            "gamerules" to literalize(value.gamerules),
            "spawn" to literalize(value.spawn),
            "border" to literalize(value.border),
    )
    private fun wireSchedulerPluginTasks(value: SchedulerPluginTasks): Map<String, Any?> = linkedMapOf(
            "plugin" to literalize(value.plugin),
            "pending" to literalize(value.pending),
            "sync" to literalize(value.sync),
            "async" to literalize(value.async),
    )
    private fun wireSchedulerSection(value: SchedulerSection): Map<String, Any?> = linkedMapOf(
            "pendingTasks" to literalize(value.pendingTasks),
            "activeWorkers" to literalize(value.activeWorkers),
    )
    private fun wireSchedulerTaskSample(value: SchedulerTaskSample): Map<String, Any?> = linkedMapOf(
            "taskId" to literalize(value.taskId),
            "plugin" to literalize(value.plugin),
            "sync" to literalize(value.sync),
            "cancelled" to literalize(value.cancelled),
    )
    private fun wireSchedulerTasksResult(value: SchedulerTasksResult): Map<String, Any?> = linkedMapOf(
            "pendingTasks" to literalize(value.pendingTasks),
            "activeWorkers" to literalize(value.activeWorkers),
            "byPlugin" to literalize(value.byPlugin),
            "sample" to literalize(value.sample),
    )
    private fun wireScoreboardObjectiveDetail(value: ScoreboardObjectiveDetail): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "displayName" to literalize(value.displayName),
            "criteria" to literalize(value.criteria),
            "displaySlot" to literalize(value.displaySlot),
            "modifiable" to literalize(value.modifiable),
            "scores" to literalize(value.scores),
    )
    private fun wireScoreboardObjectiveEntry(value: ScoreboardObjectiveEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "displayName" to literalize(value.displayName),
    )
    private fun wireScoreboardReadResult(value: ScoreboardReadResult): Map<String, Any?> = linkedMapOf(
            "objectives" to literalize(value.objectives),
            "teams" to literalize(value.teams),
            "entryCount" to literalize(value.entryCount),
    )
    private fun wireScoreboardSection(value: ScoreboardSection): Map<String, Any?> = linkedMapOf(
            "objectives" to literalize(value.objectives),
            "teams" to literalize(value.teams),
    )
    private fun wireScoreboardTeamDetail(value: ScoreboardTeamDetail): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "displayName" to literalize(value.displayName),
            "size" to literalize(value.size),
            "entries" to literalize(value.entries),
    )
    private fun wireScoreboardTeamEntry(value: ScoreboardTeamEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "size" to literalize(value.size),
    )
    private fun wireSectionError(value: SectionError): Map<String, Any?> = linkedMapOf(
            "error" to literalize(value.error),
    )
    private fun wireSpawnPointEntry(value: SpawnPointEntry): Map<String, Any?> = linkedMapOf(
            "x" to literalize(value.x),
            "y" to literalize(value.y),
            "z" to literalize(value.z),
            "yaw" to literalize(value.yaw),
    )
    private fun wireStatusJvmSection(value: StatusJvmSection): Map<String, Any?> = linkedMapOf(
            "heapUsedMb" to literalize(value.heapUsedMb),
            "heapMaxMb" to literalize(value.heapMaxMb),
            "threads" to literalize(value.threads),
            "pid" to literalize(value.pid),
            "javaVersion" to literalize(value.javaVersion),
            "os" to literalize(value.os),
    )
    private fun wireStatusPlayerEntry(value: StatusPlayerEntry): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "uuid" to literalize(value.uuid),
            "world" to literalize(value.world),
            "gamemode" to literalize(value.gamemode),
            "op" to literalize(value.op),
            "health" to literalize(value.health),
            "food" to literalize(value.food),
            "level" to literalize(value.level),
            "ping" to literalize(value.ping),
            "address" to literalize(value.address),
    )
    private fun wireStatusResult(value: StatusResult): Map<String, Any?> = linkedMapOf(
            "collectedAt" to literalize(value.collectedAt),
            "server" to literalize(value.server),
            "tick" to literalize(value.tick),
            "jvm" to literalize(value.jvm),
            "worlds" to literalize(value.worlds),
            "plugins" to literalize(value.plugins),
    )
    private fun wireStatusServerSection(value: StatusServerSection): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "version" to literalize(value.version),
            "bukkitVersion" to literalize(value.bukkitVersion),
            "motd" to literalize(value.motd),
            "port" to literalize(value.port),
            "ip" to literalize(value.ip),
            "onlinePlayers" to literalize(value.onlinePlayers),
            "maxPlayers" to literalize(value.maxPlayers),
            "onlineMode" to literalize(value.onlineMode),
            "whitelistEnabled" to literalize(value.whitelistEnabled),
            "allowNether" to literalize(value.allowNether),
            "allowEnd" to literalize(value.allowEnd),
            "viewDistance" to literalize(value.viewDistance),
            "defaultGamemode" to literalize(value.defaultGamemode),
            "uptimeMs" to literalize(value.uptimeMs),
    )
    private fun wireTickSamplesResult(value: TickSamplesResult): Map<String, Any?> = linkedMapOf(
            "available" to literalize(value.available),
            "sampleCount" to literalize(value.sampleCount),
            "averageMs" to literalize(value.averageMs),
            "p50Ms" to literalize(value.p50Ms),
            "p95Ms" to literalize(value.p95Ms),
            "p99Ms" to literalize(value.p99Ms),
            "maxMs" to literalize(value.maxMs),
            "sampleOrder" to literalize(value.sampleOrder),
            "samples" to literalize(value.samples),
            "sampleNote" to literalize(value.sampleNote),
            "currentTick" to literalize(value.currentTick),
    )
    private fun wireTickSection(value: TickSection): Map<String, Any?> = linkedMapOf(
            "tps1" to literalize(value.tps1),
            "tps5" to literalize(value.tps5),
            "tps15" to literalize(value.tps15),
            "mspt" to literalize(value.mspt),
            "available" to literalize(value.available),
    )
    private fun wireTypeCount(value: TypeCount): Map<String, Any?> = linkedMapOf(
            "type" to literalize(value.type),
            "count" to literalize(value.count),
    )
    private fun wireWhitelistResult(value: WhitelistResult): Map<String, Any?> = linkedMapOf(
            "enabled" to literalize(value.enabled),
            "players" to literalize(value.players),
            "readOnly" to literalize(value.readOnly),
            "unresolvedCount" to literalize(value.unresolvedCount),
    )
    private fun wireWorldBorderEntry(value: WorldBorderEntry): Map<String, Any?> = linkedMapOf(
            "centerX" to literalize(value.centerX),
            "centerZ" to literalize(value.centerZ),
            "size" to literalize(value.size),
            "warningDistance" to literalize(value.warningDistance),
            "damageAmount" to literalize(value.damageAmount),
    )
    private fun wireWorldDetailResult(value: WorldDetailResult): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "seed" to literalize(value.seed),
            "generateStructures" to literalize(value.generateStructures),
            "keepSpawnInMemory" to literalize(value.keepSpawnInMemory),
            "seaLevel" to literalize(value.seaLevel),
            "hardcore" to literalize(value.hardcore),
            "minHeight" to literalize(value.minHeight),
            "maxHeight" to literalize(value.maxHeight),
            "viewDistance" to literalize(value.viewDistance),
            "simulationDistance" to literalize(value.simulationDistance),
            "forceLoadedChunks" to literalize(value.forceLoadedChunks),
            "pluginChunkTickets" to literalize(value.pluginChunkTickets),
            "chunkCount" to literalize(value.chunkCount),
            "entityCount" to literalize(value.entityCount),
            "tileEntityCount" to literalize(value.tileEntityCount),
            "tickableTileEntityCount" to literalize(value.tickableTileEntityCount),
            "spawn" to literalize(value.spawn),
            "structures" to literalize(value.structures),
    )
    private fun wireWorldDetailSpawn(value: WorldDetailSpawn): Map<String, Any?> = linkedMapOf(
            "x" to literalize(value.x),
            "y" to literalize(value.y),
            "z" to literalize(value.z),
    )
    private fun wireWorldGamerules(value: WorldGamerules): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "rules" to literalize(value.rules),
    )
    private fun wireWorldSummary(value: WorldSummary): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "environment" to literalize(value.environment),
            "difficulty" to literalize(value.difficulty),
            "pvp" to literalize(value.pvp),
            "players" to literalize(value.players),
            "loadedChunks" to literalize(value.loadedChunks),
            "entities" to literalize(value.entities),
            "tileEntities" to literalize(value.tileEntities),
            "time" to literalize(value.time),
            "fullTime" to literalize(value.fullTime),
            "storm" to literalize(value.storm),
            "thundering" to literalize(value.thundering),
            "autoSave" to literalize(value.autoSave),
            "seed" to literalize(value.seed),
    )
    private fun wireGameruleReceipt(value: GameruleReceipt): Map<String, Any?> = linkedMapOf(
            "key" to literalize(value.key),
            "value" to literalize(value.value),
            "applied" to literalize(value.applied),
    )
    private fun wireRuntimeSettingsReport(value: RuntimeSettingsReport): Map<String, Any?> = linkedMapOf(
            "server" to literalize(value.server),
            "worlds" to literalize(value.worlds),
            "collectedAt" to literalize(value.collectedAt),
    )
    private fun wireWorldSettingsGroup(value: WorldSettingsGroup): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "settings" to literalize(value.settings),
    )
    private fun wireServerOpsSettingEntry(value: ServerOpsSettingEntry): Map<String, Any?> = linkedMapOf(
            "key" to literalize(value.key),
            "label" to literalize(value.label),
            "value" to literalize(value.value),
            "type" to literalize(value.type),
            "editable" to literalize(value.editable),
            "hint" to literalize(value.hint),
            "options" to literalize(value.options),
    )
    private fun wireViewDistanceReceipt(value: ViewDistanceReceipt): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "requested" to literalize(value.requested),
            "viewDistance" to literalize(value.viewDistance),
            "applied" to literalize(value.applied),
            "note" to literalize(value.note),
    )
    private fun wireSetReceipt(value: SetReceipt): Map<String, Any?> = linkedMapOf(
            "key" to literalize(value.key),
            "value" to literalize(value.value),
            "requested" to literalize(value.requested),
            "applied" to literalize(value.applied),
            "note" to literalize(value.note),
    )
    private fun wireCommandDescription(value: CommandDescription): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "description" to literalize(value.description),
            "usage" to literalize(value.usage),
            "aliases" to literalize(value.aliases),
            "permission" to literalize(value.permission),
            "plugin" to literalize(value.plugin),
            "namespace" to literalize(value.namespace),
    )
    private fun wireCommandListSnapshot(value: CommandListSnapshot): Map<String, Any?> = linkedMapOf(
            "total" to literalize(value.total),
            "commands" to literalize(value.commands),
    )
    private fun wireExecuteReceipt(value: ExecuteReceipt): Map<String, Any?> = linkedMapOf(
            "command" to literalize(value.command),
            "accepted" to literalize(value.accepted),
            "note" to literalize(value.note),
    )
    private fun wireHelpSnapshot(value: HelpSnapshot): Map<String, Any?> = linkedMapOf(
            "total" to literalize(value.total),
            "topics" to literalize(value.topics),
    )
    private fun wireHelpTopic(value: HelpTopic): Map<String, Any?> = linkedMapOf(
            "name" to literalize(value.name),
            "short" to literalize(value.short),
            "full" to literalize(value.full),
    )
    private fun wireGameruleSetReceipt(value: GameruleSetReceipt): Map<String, Any?> = linkedMapOf(
            "rule" to literalize(value.rule),
            "value" to literalize(value.value),
            "worlds" to literalize(value.worlds),
    )
    private fun wirePlayerActionReceipt(value: PlayerActionReceipt): Map<String, Any?> = linkedMapOf(
            "player" to literalize(value.player),
            "action" to literalize(value.action),
            "ok" to literalize(value.ok),
            "changed" to literalize(value.changed),
            "note" to literalize(value.note),
    )
    private fun wireWhitelistReceipt(value: WhitelistReceipt): Map<String, Any?> = linkedMapOf(
            "action" to literalize(value.action),
            "enabled" to literalize(value.enabled),
            "players" to literalize(value.players),
            "kicked" to literalize(value.kicked),
    )
    private fun wireWorldUpdate(value: WorldUpdate): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "difficulty" to literalize(value.difficulty),
            "pvp" to literalize(value.pvp),
            "autoSave" to literalize(value.autoSave),
            "time" to literalize(value.time),
            "weather" to literalize(value.weather),
    )
    private fun wireWorldUpdateReceipt(value: WorldUpdateReceipt): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "applied" to literalize(value.applied),
            "difficulty" to literalize(value.difficulty),
            "pvp" to literalize(value.pvp),
            "time" to literalize(value.time),
    )
    private fun wireActionBarReceipt(value: ActionBarReceipt): Map<String, Any?> = linkedMapOf(
            "message" to literalize(value.message),
            "recipients" to literalize(value.recipients),
    )
    private fun wireTitleReceipt(value: TitleReceipt): Map<String, Any?> = linkedMapOf(
            "title" to literalize(value.title),
            "subtitle" to literalize(value.subtitle),
            "recipients" to literalize(value.recipients),
    )
    private fun wireAdminReceipt(value: AdminReceipt): Map<String, Any?> = linkedMapOf(
            "player" to literalize(value.player),
            "action" to literalize(value.action),
            "value" to literalize(value.value),
            "ok" to literalize(value.ok),
    )
    private fun wireBanListSnapshot(value: BanListSnapshot): Map<String, Any?> = linkedMapOf(
            "players" to literalize(value.players),
            "ips" to literalize(value.ips),
    )
    private fun wireBroadcastReceipt(value: BroadcastReceipt): Map<String, Any?> = linkedMapOf(
            "message" to literalize(value.message),
            "online" to literalize(value.online),
    )
    private fun wireOperatorListSnapshot(value: OperatorListSnapshot): Map<String, Any?> = linkedMapOf(
            "operators" to literalize(value.operators),
    )
    private fun wirePluginToggleReceipt(value: PluginToggleReceipt): Map<String, Any?> = linkedMapOf(
            "plugin" to literalize(value.plugin),
            "enabled" to literalize(value.enabled),
            "changed" to literalize(value.changed),
    )
    private fun wireSaveAllReceipt(value: SaveAllReceipt): Map<String, Any?> = linkedMapOf(
            "saved" to literalize(value.saved),
            "worlds" to literalize(value.worlds),
    )
    private fun wireBorderReceipt(value: BorderReceipt): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "size" to literalize(value.size),
            "centerX" to literalize(value.centerX),
            "centerZ" to literalize(value.centerZ),
            "damageAmount" to literalize(value.damageAmount),
            "warningDistance" to literalize(value.warningDistance),
    )
    private fun wireBorderUpdate(value: BorderUpdate): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "size" to literalize(value.size),
            "centerX" to literalize(value.centerX),
            "centerZ" to literalize(value.centerZ),
            "damageAmount" to literalize(value.damageAmount),
            "warningDistance" to literalize(value.warningDistance),
    )
    private fun wireSaveAllWorldsReceipt(value: SaveAllWorldsReceipt): Map<String, Any?> = linkedMapOf(
            "saved" to literalize(value.saved),
            "worlds" to literalize(value.worlds),
    )
    private fun wireSaveWorldReceipt(value: SaveWorldReceipt): Map<String, Any?> = linkedMapOf(
            "saved" to literalize(value.saved),
    )
    private fun wireSpawnBlock(value: SpawnBlock): Map<String, Any?> = linkedMapOf(
            "x" to literalize(value.x),
            "y" to literalize(value.y),
            "z" to literalize(value.z),
    )
    private fun wireSpawnPoint(value: SpawnPoint): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "x" to literalize(value.x),
            "y" to literalize(value.y),
            "z" to literalize(value.z),
            "yaw" to literalize(value.yaw),
            "pitch" to literalize(value.pitch),
    )
    private fun wireSpawnReceipt(value: SpawnReceipt): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "spawn" to literalize(value.spawn),
            "note" to literalize(value.note),
    )
    private fun wireUnloadReceipt(value: UnloadReceipt): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "unloaded" to literalize(value.unloaded),
            "saved" to literalize(value.saved),
    )
    private fun wireWorldEntry(value: WorldEntry): Map<String, Any?> = linkedMapOf(
            "world" to literalize(value.world),
            "environment" to literalize(value.environment),
            "type" to literalize(value.type),
            "seed" to literalize(value.seed),
    )
}
