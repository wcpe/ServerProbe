package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.read

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ContractKeys.assertKeys

/**
 * `serverops` 只读诊断域返回结构的键名契约（详见 config 包契约测试的注释）。
 *
 * 这个包是动作输出最深的域（state 全量运行态十几层嵌套），键名漂移风险最高，
 * 契约覆盖也最全——每个 data class 的字段集合都与线上键集合锁定。
 */
class ServerOpsReadContractTest {

    // ---------- status / state 总览 ----------

    @Test
    @DisplayName("status 总览键集合")
    fun statusKeys() {
        assertKeys(StatusResult::class, "collectedAt", "server", "tick", "jvm", "worlds", "plugins")
        assertKeys(TickSection::class, "tps1", "tps5", "tps15", "mspt", "available")
        assertKeys(
            StatusServerSection::class,
            "name", "version", "bukkitVersion", "motd", "port", "ip", "onlinePlayers", "maxPlayers",
            "onlineMode", "whitelistEnabled", "allowNether", "allowEnd", "viewDistance", "defaultGamemode", "uptimeMs",
        )
        assertKeys(StatusJvmSection::class, "heapUsedMb", "heapMaxMb", "threads", "pid", "javaVersion", "os")
        assertKeys(
            WorldSummary::class,
            "name", "environment", "difficulty", "pvp", "players", "loadedChunks", "entities", "tileEntities",
            "time", "fullTime", "storm", "thundering", "autoSave", "seed",
        )
        assertKeys(PluginSection::class, "total", "items")
        assertKeys(PluginSummary::class, "name", "version", "enabled", "authors")
    }

    @Test
    @DisplayName("players 在线玩家键集合")
    fun playersKeys() {
        assertKeys(PlayersResult::class, "total", "max", "players")
        assertKeys(
            StatusPlayerEntry::class,
            "name", "uuid", "world", "gamemode", "op", "health", "food", "level", "ping", "address",
        )
    }

    @Test
    @DisplayName("gamerules / whitelist 键集合")
    fun gamerulesWhitelistKeys() {
        assertKeys(GamerulesResult::class, "worlds")
        assertKeys(WorldGamerules::class, "world", "rules")
        assertKeys(WhitelistResult::class, "enabled", "players")
    }

    @Test
    @DisplayName("state 全量运行态顶层键集合")
    fun runtimeStateKeys() = assertKeys(
        RuntimeState::class,
        "collectedAt", "server", "tick", "jvm", "worlds", "players", "plugins", "scheduler", "listeners", "classloader", "scoreboard",
    )

    @Test
    @DisplayName("state 服务器分区键集合（含 hasWhitelistPermission 已移除的核对）")
    fun runtimeServerKeys() = assertKeys(
        RuntimeServerSection::class,
        "name", "version", "bukkitVersion", "motd", "port", "ip", "onlinePlayers", "maxPlayers",
        "onlineMode", "whitelist", "defaultGamemode", "viewDistance", "simulationDistance", "idleTimeout",
        "allowNether", "allowEnd", "connectionThrottle", "spawnRadius", "uptimeMs",
    )

    @Test
    @DisplayName("state 世界分区键集合")
    fun runtimeWorldKeys() = assertKeys(
        RuntimeWorldEntry::class,
        "name", "uuid", "environment", "difficulty", "pvp", "autoSave", "allowMonsters", "allowAnimals",
        "keepSpawnInMemory", "time", "fullTime", "storm", "thundering", "seed", "minHeight", "maxHeight",
        "players", "loadedChunks", "tickingChunks", "residentChunks", "entities", "tileEntities",
        "entityTypes", "tileEntityTypes", "gamerules", "spawn", "border",
    )

    @Test
    @DisplayName("state 玩家分区键集合")
    fun runtimePlayerKeys() = assertKeys(
        RuntimePlayerEntry::class,
        "name", "uuid", "world", "x", "y", "z", "yaw", "pitch", "gamemode", "flying", "allowFlight",
        "health", "food", "saturation", "level", "exp", "ping", "address", "op", "whitelisted",
        "firstPlayed", "lastPlayed", "walkSpeed", "flySpeed", "invulnerable", "sneaking", "sprinting",
        "sleeping", "team", "locale", "clientBrand", "effects", "inventoryItems",
    )

    @Test
    @DisplayName("state 杂项分区键集合")
    fun runtimeMiscKeys() {
        assertKeys(TypeCount::class, "type", "count")
        assertKeys(SpawnPointEntry::class, "x", "y", "z", "yaw")
        assertKeys(WorldBorderEntry::class, "centerX", "centerZ", "size", "warningDistance", "damageAmount")
        assertKeys(PotionEffectEntry::class, "type", "durationTicks", "amplifier")
        assertKeys(
            RuntimePluginEntry::class,
            "name", "version", "enabled", "authors", "main", "apiVersion", "depends", "softDepends", "commands",
        )
        assertKeys(SchedulerSection::class, "pendingTasks", "activeWorkers")
        assertKeys(ListenersSection::class, "handlerLists", "scannedLists", "registeredListeners", "byPlugin")
        assertKeys(ListenerPluginCount::class, "plugin", "count")
        assertKeys(ClassloaderSection::class, "pluginCount", "distinctLoaders", "loaders")
        assertKeys(ScoreboardSection::class, "objectives", "teams")
        assertKeys(ScoreboardObjectiveEntry::class, "name", "displayName")
        assertKeys(ScoreboardTeamEntry::class, "name", "size")
        assertKeys(SectionError::class, "error")
    }

    // ---------- JVM ----------

    @Test
    @DisplayName("jvm 快照键集合")
    fun jvmKeys() {
        assertKeys(
            JvmSnapshot::class,
            "javaVersion", "javaVendor", "vmName", "os", "availableProcessors", "systemLoadAverage",
            "heapUsedMb", "heapCommittedMb", "heapMaxMb", "threads", "peakThreads", "daemonThreads",
            "deadlockedThreads", "classesLoaded", "classesTotal", "classesUnloaded", "pools", "gc",
        )
        assertKeys(MemoryPoolInfo::class, "name", "type", "usedMb", "maxMb")
        assertKeys(GcCollectorInfo::class, "name", "count", "timeMs")
    }

    // ---------- Introspect（API 拆透） ----------

    @Test
    @DisplayName("scoreboard.read 键集合")
    fun scoreboardKeys() {
        assertKeys(ScoreboardReadResult::class, "objectives", "teams", "entryCount")
        assertKeys(
            ScoreboardObjectiveDetail::class,
            "name", "displayName", "criteria", "displaySlot", "modifiable", "scores",
        )
        assertKeys(ObjectiveScoreEntry::class, "entry", "value")
        assertKeys(ScoreboardTeamDetail::class, "name", "displayName", "size", "entries")
    }

    @Test
    @DisplayName("scheduler.tasks 键集合")
    fun schedulerTasksKeys() {
        assertKeys(SchedulerTasksResult::class, "pendingTasks", "activeWorkers", "byPlugin", "sample")
        assertKeys(SchedulerPluginTasks::class, "plugin", "pending", "sync", "async")
        assertKeys(SchedulerTaskSample::class, "taskId", "plugin", "sync", "cancelled")
    }

    @Test
    @DisplayName("plugin.detail 键集合")
    fun pluginDetailKeys() {
        assertKeys(
            PluginDetailResult::class,
            "name", "version", "enabled", "main", "apiVersion", "authors", "depends", "softDepends",
            "loadBefore", "missingDepends", "missingSoftDepends", "listeners", "permissions", "commands",
        )
        // permissions 元素为手工组装的字面键 Map（name/default/children），不是 data class——
        // children 的子权限名键含 `.`，序列化分裂问题待 core 层统一修复，见采集处注释。
    }

    @Test
    @DisplayName("world.detail 键集合")
    fun worldDetailKeys() {
        assertKeys(
            WorldDetailResult::class,
            "name", "seed", "generateStructures", "keepSpawnInMemory", "seaLevel", "hardcore",
            "minHeight", "maxHeight", "viewDistance", "simulationDistance", "forceLoadedChunks",
            "pluginChunkTickets", "chunkCount", "entityCount", "tileEntityCount", "tickableTileEntityCount",
            "spawn", "structures",
        )
        assertKeys(WorldDetailSpawn::class, "x", "y", "z")
    }

    @Test
    @DisplayName("entity.detail 键集合")
    fun entityDetailKeys() {
        assertKeys(
            EntityDetailResult::class,
            "worlds", "filterType", "filterChunk", "total", "byType", "sample", "goalsUnsupported",
        )
        assertKeys(ChunkFilter::class, "x", "z")
        assertKeys(
            EntitySampleEntry::class,
            "uuid", "type", "world", "x", "y", "z", "ticksLived", "customName", "health", "aware", "target",
        )
    }

    @Test
    @DisplayName("plugin.health 键集合")
    fun pluginHealthKeys() {
        assertKeys(PluginHealthResult::class, "serverVersion", "pluginCount", "issueCount", "issues", "plugins")
        assertKeys(PluginHealthIssue::class, "plugin", "kind", "severity", "detail", "suggestion")
        assertKeys(
            PluginHealthRow::class,
            "name", "version", "enabled", "apiVersion", "listeners", "depends", "missingDepends", "missingSoftDepends",
        )
    }

    // ---------- Extras（诊断） ----------

    @Test
    @DisplayName("chunk.heat / tick.samples 键集合")
    fun extrasKeys() {
        assertKeys(ChunkHeatResult::class, "collectedAt", "worlds", "note")
        assertKeys(ChunkHeatWorld::class, "world", "chunks", "entities", "busiest", "averagePerChunk")
        assertKeys(ChunkHeatEntry::class, "x", "z", "entities")
        assertKeys(
            TickSamplesResult::class,
            "available", "sampleCount", "averageMs", "p50Ms", "p95Ms", "p99Ms", "maxMs",
            "sampleOrder", "samples", "sampleNote", "currentTick",
        )
    }
}
