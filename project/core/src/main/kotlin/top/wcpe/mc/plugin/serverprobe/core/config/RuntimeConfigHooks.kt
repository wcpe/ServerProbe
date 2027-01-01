package top.wcpe.mc.plugin.serverprobe.core.config

import taboolib.module.configuration.Configuration
import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.util.concurrent.ConcurrentHashMap

/**
 * 各平台只注册自己已经装配的组件。配置变更在后台串行处理，注册、注销及普通读取不等磁盘和网络。
 * 回调按有效配置差异重配自身，重复执行应当幂等。
 */
object RuntimeConfigHooks {
    private val handlers = ConcurrentHashMap<String, () -> Unit>()

    /** 只有重新读入本地线路参数时才重建连接。托管推送和临时调试不应触发断线。 */
    @Volatile
    internal var restartBridge: (() -> Unit)? = null

    @Volatile
    internal var debugOverride: Boolean? = null
        private set

    fun register(name: String, reconfigure: () -> Unit) {
        handlers[name] = reconfigure
    }

    fun unregister(name: String) {
        handlers.remove(name)
    }

    /** 只允许后台命令或托管配置工作线程调用，禁止在 tick 和 Netty 回调中执行。 */
    @Synchronized
    fun reload() {
        val file = requireNotNull(ProbeConfig.conf.file)
        // TabooLib.reload 会先清空旧实例。独立解析候选，失败时保留上次工作配置且不回显文件内容。
        val next = file.bufferedReader().use { Configuration.loadFromReader(it) }
        next.file = file
        validate(next)
        change(next, null)
    }

    /** 临时模式只存在于本次运行，显式 reload 或下发 debug 后恢复配置控制。 */
    @Synchronized
    fun setDebug(enabled: Boolean?) = change(ProbeConfig.conf, enabled)

    internal fun validate(config: Configuration) {
        val keys = config.getKeys(true)
        require(keys.isNotEmpty())
        for (key in keys) {
            if (config.isConfigurationSection(key)) continue
            val path = key.removePrefix("profiles.prod.").removePrefix("profiles.debug.")
            if (key.startsWith("profiles.")) require(path in ManagedConfigResolver.profileKeys)
            validateValue(path, config.get(key))
        }
    }

    private fun validateValue(key: String, value: Any?) {
        when {
            key.endsWith(".enabled") || key.endsWith("-enabled") || key in booleanKeys -> require(value is Boolean)
            key == "history-capacity" -> require(asInt(value) in 1..ProbeConfig.MAX_HISTORY_CAPACITY)
            key == ProbeConfig.KEY_WORLD_CHUNKS_PER_TICK -> require(asInt(value) in 1..ProbeConfig.MAX_WORLD_CHUNKS_PER_TICK)
            key.endsWith("-period-ticks") || key == "cpu.window-rounds" ->
                require(value != null && (ConfigValueCoercion.asLong(value) ?: 0L) > 0L)
            key in portKeys -> require(asInt(value) in 0..MAX_PORT)
        }
    }

    private fun asInt(value: Any?): Int = value?.let(ConfigValueCoercion::asInt) ?: -1

    private const val MAX_PORT = 65_535
    private val portKeys = setOf("metrics.port", "web.port", "mcp.port")
    private val booleanKeys = setOf(
        "debug", "world.entity-types", "http-monitor.log-to-console", "http-monitor.log-headers",
        "alert.channels.log", "alert.channels.in-game",
    )

    @Synchronized
    internal fun change(next: Configuration, override: Boolean?) {
        val previous = ProbeConfig.conf
        val previousOverride = debugOverride
        val reconnect = previous !== next && restartBridge != null && bridgeValues(previous) != bridgeValues(next)
        if (reconnect) validateEndpoint(next)
        var bridgeChanged = false
        ProbeConfig.publish(next)
        debugOverride = override
        runCatching {
            refresh()
            if (reconnect) {
                bridgeChanged = true
                restartBridge?.invoke()
            }
        }.onFailure { failure ->
            ProbeConfig.publish(previous)
            debugOverride = previousOverride
            restoreHooks(failure)
            if (bridgeChanged) runCatching { restartBridge?.invoke() }.onFailure(failure::addSuppressed)
        }.getOrThrow()
    }

    internal fun validateEndpoint(next: Configuration) {
        if (ManagedConfigResolver.isManaged() || !next.getBoolean("bridge.enabled", false)) return
        val uri = java.net.URI(next.getString("bridge.url").orEmpty().trim())
        require(uri.scheme == "ws" && !uri.host.isNullOrBlank() && uri.userInfo == null)
        require(uri.port == -1 || uri.port in 1..MAX_PORT)
        require(!next.getString("bridge.token").isNullOrBlank())
    }

    private fun bridgeValues(config: Configuration): Map<String, Any?> =
        config.getKeys(true).filter { it.startsWith("bridge.") }.associateWith { config.get(it) }

    /** 与本地重载共用串行边界。在托管缓存回退后再恢复组件。 */
    @Synchronized
    internal fun managed(replaceDebug: Boolean, block: (() -> Unit) -> ConfigPushOutcome): ConfigPushOutcome {
        val prior = debugOverride
        var refreshed = false
        val result = block {
            if (replaceDebug) debugOverride = null
            refreshed = true
            refresh()
        }
        if (refreshed && !result.applied) {
            debugOverride = prior
            restoreHooks(null)
        }
        return result
    }

    private fun restoreHooks(failure: Throwable?) {
        runCatching { refresh() }.onFailure {
            failure?.addSuppressed(it)
            ProbeLogger.warn("部分组件未能恢复旧配置，请检查配置并重新加载")
        }
    }

    @Synchronized
    internal fun refresh() {
        if (ProbeConfig.isInitialized()) ProbeLogger.debugEnabled = ProbeConfig.debug()
        val failed = mutableListOf<String>()
        for ((name, handler) in handlers.toSortedMap()) {
            if (handlers[name] !== handler) continue
            runCatching { handler() }.onFailure {
                failed.add(name)
                ProbeLogger.warn("配置应用失败 $name (${it.javaClass.simpleName})")
            }
        }
        check(failed.isEmpty()) { failed.joinToString() }
    }
}
