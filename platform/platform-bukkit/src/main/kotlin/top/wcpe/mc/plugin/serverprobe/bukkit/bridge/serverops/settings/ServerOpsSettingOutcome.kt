package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

/**
 * `setting.set` 的写入回执（密封类型）。
 *
 * ## 为什么独立成共享文件
 *
 * 这三种回执是 settings 域的**共享写入契约**，而非 [ServerOpsRuntimeSettings] 私有：
 * [ServerOpsWorldSettings] 的世界级写入、以及面板消费方都依赖同一组键集合。
 * 若嵌在 RuntimeSettings object 内，WorldSettings 须反向引用 `ServerOpsRuntimeSettings.SetOutcome`，
 * 形成 settings 域内的双向耦合；提到与 [ServerOpsSettingEntry] 并列的顶层后，两侧都只依赖本契约。
 *
 * ## 为什么有两种形状
 *
 * 线上契约里普通设置与游戏规则的回执键集合**不同**（历史形状，面板按原样消费）：
 * 普通设置带回读校验，是五键 `{key,value,requested,applied,note}`；
 * 游戏规则值本身没有「回读不一致」语义，只有三键 `{key,value,applied}`。
 * 密封类型让两种形状各自是编译期固定的 data class，序列化字节与旧 Map 逐字一致。
 */
internal sealed interface SetOutcome

/** 普通设置写入回执：含回读校验后的实际生效值。 */
internal data class SetReceipt(
    val key: String,
    val value: Any,
    val requested: Any,
    val applied: Boolean,
    val note: String,
) : SetOutcome

/** 游戏规则写入回执：值即所求（无回读不一致语义，不带 requested/note）。 */
internal data class GameruleReceipt(
    val key: String,
    val value: String,
    val applied: Boolean,
) : SetOutcome
