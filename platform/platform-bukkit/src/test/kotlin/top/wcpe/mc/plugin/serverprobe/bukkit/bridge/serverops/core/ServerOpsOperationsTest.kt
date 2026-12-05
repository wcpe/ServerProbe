package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** [ServerOpsOperations] 的超时后状态登记。 */
class ServerOpsOperationsTest {

    @Test
    @DisplayName("操作号可查询从排队到成功的最终状态")
    fun tracksOperationUntilSuccess() {
        val id = ServerOpsOperations.begin("测试操作")
        assertEquals("QUEUED", ServerOpsOperations.status(id)["status"])
        ServerOpsOperations.running(id)
        assertEquals("RUNNING", ServerOpsOperations.status(id)["status"])
        ServerOpsOperations.success(id)
        assertEquals("SUCCEEDED", ServerOpsOperations.status(id)["status"])
    }

    @Test
    @DisplayName("操作号可查询失败原因与取消状态")
    fun tracksFailureAndCancellation() {
        val failed = ServerOpsOperations.begin("失败操作")
        ServerOpsOperations.failure(failed, "测试失败")
        assertEquals("FAILED", ServerOpsOperations.status(failed)["status"])
        assertEquals("测试失败", ServerOpsOperations.status(failed)["detail"])

        val cancelled = ServerOpsOperations.begin("取消操作")
        ServerOpsOperations.cancelled(cancelled)
        assertEquals("CANCELLED", ServerOpsOperations.status(cancelled)["status"])
    }

    @Test
    @DisplayName("未知操作号返回键不存在而不是伪造状态")
    fun unknownOperationIsRejected() {
        val failure = assertThrows(ServerOpsFailure::class.java) {
            ServerOpsOperations.status("missing-operation")
        }
        assertEquals("KEY_NOT_FOUND", failure.code)
    }
}
