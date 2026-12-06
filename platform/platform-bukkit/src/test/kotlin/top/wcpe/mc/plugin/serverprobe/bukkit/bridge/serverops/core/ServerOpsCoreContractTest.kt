package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ContractKeys.assertKeys

/**
 * `serverops` 基础设施域返回结构的键名契约（详见 config 包契约测试的注释）。
 */
class ServerOpsCoreContractTest {

    @Test
    @DisplayName("operation.status 快照键集合")
    fun statusSnapshotKeys() = assertKeys(
        ServerOpsOperations.StatusSnapshot::class,
        "id", "description", "status", "detail", "createdAt", "finishedAt",
    )
}
