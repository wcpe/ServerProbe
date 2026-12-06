package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

/**
 * 配置出桥前的敏感值脱敏。
 *
 * `server.properties` 里有 `rcon.password`，第三方生态配置常含数据库/令牌字段。
 * 这些值一旦随 `config.read` 回执或 `config.set` 回执原文出桥，
 * 控制面的一次普通读取就变成了凭据窃取通道——脱敏是不可关闭的默认行为。
 *
 * 判宽不判窄：路径里含任一标记片段即整值掩码。宁可把一个无害的 `tokenize` 掩掉，
 * 也不能把 `database.secret` 放出去。
 */
internal object ServerOpsRedaction {

    /** 固定长度掩码——不回显原值长度，避免泄露凭据强度信息。 */
    const val MASK = "********"

    private val MARKERS = listOf(
        "password", "passwd", "secret", "token", "credential",
        "apikey", "api-key", "privatekey", "private-key",
        "accesskey", "access-key", "authkey", "auth-key",
    )

    /** 路径（点分或 properties 扁平键）是否命中敏感标记。 */
    fun isSensitive(path: String): Boolean {
        val lower = path.lowercase()
        return MARKERS.any { lower.contains(it) }
    }

    /** 按路径脱敏：敏感值返回 [MASK]，其余原样。 */
    fun redact(path: String, value: String): String = if (isSensitive(path)) MASK else value
}
