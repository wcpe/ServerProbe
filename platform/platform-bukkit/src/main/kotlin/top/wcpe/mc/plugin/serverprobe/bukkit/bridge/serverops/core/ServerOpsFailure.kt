package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.core

/**
 * `serverops` 域的可读失败。
 *
 * 业务桥约定 Provider「绝不抛异常、失败返回 ActionResult.fail」，但动作内部几十处校验
 * 若每处都手写 `return ActionResult.fail(...)`，主流程会被返回值判断切碎。这里用异常承载
 * 失败，由 [ServerOpsBusinessProvider.dispatch] 统一转成 `ActionResult.fail(code, message)`——
 * 异常只在域内部流转，不会穿过桥的边界。
 *
 * @property code 机器可读错误码；必须落在 manifest 声明的 errorCodes 内。
 */
internal class ServerOpsFailure(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
    val metadata: Map<String, String> = emptyMap(),
) : RuntimeException(message, cause) {

    companion object {
        /** payload 缺失、类型不符或越界。 */
        fun invalid(message: String): ServerOpsFailure = ServerOpsFailure("INVALID_PAYLOAD", message)

        /** 配置文件名不在托管清单内（不接受任意路径）。 */
        fun unmanaged(message: String): ServerOpsFailure = ServerOpsFailure("FILE_UNMANAGED", message)

        /** 托管文件在磁盘上不存在。 */
        fun missing(message: String): ServerOpsFailure = ServerOpsFailure("FILE_NOT_FOUND", message)

        /** 要删除/读取的键不存在。 */
        fun noKey(message: String): ServerOpsFailure = ServerOpsFailure("KEY_NOT_FOUND", message)

        /** 运行期不支持（例如旧服务端没有该 API）。 */
        fun unsupported(message: String): ServerOpsFailure = ServerOpsFailure("UNSUPPORTED", message)
    }
}
