package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertTrue

internal fun ProviderHealthRegistry.awaitSweep() {
    assertTrue(awaitRefreshIdle(5_000)) { "等待健康刷新完成超时，当前快照 ${snapshot()}" }
}

internal fun awaitRefreshed(registry: ProviderHealthRegistry, domain: String) {
    registry.awaitSweep()
    assertTrue(registry.viewOf(domain).refreshedAtMs != 0L, "域 $domain 应已刷新")
}
