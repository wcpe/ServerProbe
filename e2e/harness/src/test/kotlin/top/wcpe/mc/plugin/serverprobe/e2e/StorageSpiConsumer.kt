package top.wcpe.mc.plugin.serverprobe.e2e

import top.wcpe.mc.plugin.serverprobe.ServerProbeStorageApi
import top.wcpe.mc.plugin.serverprobe.api.store.MetricStore

class StorageSpiConsumer {

    fun installAndClose(store: MetricStore) {
        ServerProbeStorageApi.install(store).close()
    }
}
