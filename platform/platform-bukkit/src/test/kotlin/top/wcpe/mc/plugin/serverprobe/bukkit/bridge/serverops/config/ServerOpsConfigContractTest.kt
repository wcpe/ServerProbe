package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.config

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.ContractKeys.assertKeys

/**
 * `serverops` 配置域返回结构的键名契约。
 *
 * 面板/控制面按线上 JSON 键名消费回执；data class 序列化按字段名产出键。
 * 本测锁死「字段名 == 契约键名」，防止重构时重命名字段无意间破坏面板——
 * 字节级正确性由真机联调验证（单测类路径无 nightconfig，见 ContractKeys 注释）。
 */
class ServerOpsConfigContractTest {

    @Test
    @DisplayName("config.catalog 文件描述键集合")
    fun configFileInfoKeys() = assertKeys(
        ConfigFileInfo::class,
        "file", "label", "relative", "format", "applies", "note", "exists", "sizeBytes", "modifiedAt",
    )

    @Test
    @DisplayName("config.catalog 返回键集合")
    fun catalogResultKeys() = assertKeys(ConfigCatalogResult::class, "root", "files")

    @Test
    @DisplayName("config.read 返回键集合")
    fun readResultKeys() = assertKeys(
        ConfigReadResult::class,
        "file", "label", "relative", "format", "applies", "note",
        "exists", "sizeBytes", "modifiedAt", "total", "truncated", "entries",
    )

    @Test
    @DisplayName("config.set 回执键集合")
    fun setResultKeys() = assertKeys(ConfigSetResult::class, "file", "key", "value", "created", "applies", "backup")

    @Test
    @DisplayName("config.unset 回执键集合")
    fun unsetResultKeys() = assertKeys(ConfigUnsetResult::class, "file", "key", "removed", "applies", "backup")

    @Test
    @DisplayName("config 配置项条目键集合（path/value/kind）")
    fun configEntryKeys() = assertKeys(ConfigEntry::class, "path", "value", "kind")
}
