# ADR-0033：Folia global region tick 口径与映射无关桥接

## 状态
已接受；局部取代 ADR-0005 中 Folia 全局 tick 采集实现及其全局值为 N/A 的旧前提，也局部取代 ADR-0023 后果中的「Folia 全局 TPS/MSPT 继续为 N/A」表述；保留 ADR-0023 的已观测 region 身份、序列与生命周期决策，不取代 `ServerTickSampler` 抽象或 Paper/低版本实现。

## 背景

Folia 没有代表全部 ticking region 的单一主线程，但服务端仍维护一个处理时间、天气等非区域化工作的 **global region**。该 global region 有与普通 region 同构的原生 `TickData` 报告。此前把 Folia 全局 TPS/MSPT 统一标为 N/A，既丢失了官方 `/tps` 可提供的健康度，也容易让使用者误以为已观测 region 明细能够代表整台服务器。

同时，region 枚举只需编译期使用 Folia 自有的 `io.papermc.paper.threadedregions` 补丁类型；Bukkit 世界句柄、regionizer 与中心区块坐标却会经过 `net.minecraft`，且 Mojang 映射与 Spigot reobf 映射的类名、字段名和中心区块返回类型不同。把任一映射硬编码进唯一实现会在另一套生产运行时链接失败。

## 决策

1. Folia 全局 `TickSample` 从 `RegionizedServer.getGlobalTickData()` 读取原生 `TickData` 的 1m、5m、15m 报告，并将 `source` 固定为 `FOLIA_GLOBAL_REGION`。该值只表示 global region 的 tick 健康度，**不包含各普通 region 的计算负载**；普通 region 明细继续独立导出，绝不回填全局行。
2. `TickData` 的 `segmentAll()`、`segment5PercentWorst()`、`segment1PercentWorst()` 分别作为 avg、p95、p99 字段的来源。后两者是最差 5%/1% tick 段的**段均值**，不是逐 tick 排序得到的精确分位数；对外字段沿用 p95/p99 命名，但文档与呈现必须标明这是近似分位语义。
3. Folia 使用单一 `platform-bukkit-folia` 实现：枚举、`TickData` 和 `RegionStats` 读取编译期直编 `threadedregions` 类型；`FoliaRegionBridge` 只把世界句柄、`regioniser` 和中心区块坐标等 `net.minecraft` 接触点留给运行时成员解析。解析顺序覆盖已知 Mojang/Spigot 形态，并以结构兜底；查找结果按运行时类缓存，桥接层字节码不含 `net/minecraft` 引用。
4. 映射成员缺失、形态漂移或链接失败抛 `FoliaRegionAccessError`（`LinkageError`），采样链路一次告警并熔断，字段降级为 null/N/A；不得静默吞错后发布空的 region 数据或伪造全局值。

## 取代范围、限制与回滚后果

- 本 ADR 局部取代 ADR-0005 的 Folia 全局口径与实现细节，也局部取代 ADR-0023 后果中「全局 TPS/MSPT 继续为 N/A」这一项；ADR-0005 的统一采样器抽象及其他平台实现仍有效，ADR-0023 的 region 身份、序列和已观测 region 生命周期仍有效。本 ADR 不把多个 region 聚合为全局 TPS/MSPT。
- `FOLIA_GLOBAL_REGION` 不是整台服务器总负载指标：global region 忙碌时能反映非区域化工作变慢，普通 region 过载时全局行仍可能健康；需要判断区域负载必须查看 `ObservedRegionMetrics` 与世界明细。
- 最差段均值会受 `TickData` 窗口、分段实现和样本量影响，不能当作精确 p95/p99 或跨实现的统计等价物。窗口无数据、桥接失败或采样器熔断时仍按 null/N/A 处理。
- Folia 内部补丁类型和映射成员不是稳定公共 API。升级 Folia 必须重跑 Mojang 映射与 Spigot reobf 的真实场景及字节码门禁；失败时宁可关闭该指标，也不得回退到未经验证的映射硬编码。
- 若回滚本决策的实现，必须连同 `TickSampleSource.FOLIA_GLOBAL_REGION` 的输出、Prometheus/命令/API 文档和验收一并回滚；一致的旧行为是 Folia 全局字段为 null/N/A、仅保留已观测 region 明细。只回滚桥接而保留新 source 会重新暴露映射链接失败，并可能导致 region 明细全空；只回滚文档则会把 global region 健康度误报为整机负载。

## 理由

- 使用官方 global region `TickData` 与 `/tps` 全局行同源，避免把异步任务延迟或多个 region 的合成值伪装成全局 tick。
- 段均值是 Folia 原生报告实际提供的稳定统计量；明确其近似性质，比声称存在逐样本 p95/p99 更诚实，也保持现有字段兼容。
- 将真正受映射影响的少数接触点收口到运行时桥接，能够让同一份字节码覆盖 Mojang 与 Spigot reobf，同时保留编译期类型检查和失败可诊断性。

## 备选方案

- **把所有 Folia 全局值继续标为 N/A**：丢失 global region 原生健康度，否决。
- **把普通 region 样本加权合成一个全局值**：不代表 Folia 官方全局行，且会混淆区域计算负载与非区域化工作，否决。
- **按 Mojang/Spigot 映射拆多个编译变体**：维护面扩大，且无法覆盖未来映射；同一 `getCenterChunk()` 返回类型也无法共享，否决。
- **把所有 Folia 内部类型都改为反射**：失去 `threadedregions` 类型检查并扩大运行期失败面，否决。
