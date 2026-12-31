# 功能规格：Folia 已观测 region TPS/MSPT

> 状态：已交付@v0.3.0　·　关联 PRD：FR-12

> **现行口径（2026-12-17，ADR-0033）**：Folia 全局栏位取 `RegionizedServer.getGlobalTickData()` 的原生 `TickData`，与官方 `/tps` 全局行同源，`source=FOLIA_GLOBAL_REGION`；它只表示 global region 的 tick 健康度，**不含各普通 region 的计算负载**。已观测 region 明细和世界汇总独立输出，region 序列指标绝不回填全局行。`TickData` 最差 5%/1% 段均值映射为 p95/p99，字段名沿用但属于近似分位语义，不是逐 tick 精确分位。
>
> Folia 采集收敛为映射无关的 `platform-bukkit-folia` 单模块：枚举与 TickData/RegionStats 读取编译期绑定 `threadedregions` 补丁类型；`CraftWorld#getHandle`、`regioniser` 和中心区块坐标等 `net.minecraft` 接触点经 `FoliaRegionBridge` 按运行时成员解析（覆盖 Mojang/Spigot 形态及结构兜底），查找结果按类缓存，桥接层字节码零 `net/minecraft` 引用。解析失败以 `FoliaRegionAccessError`（`LinkageError`）一次熔断并记录 WARN，不静默发布空数据。详见 [ADR-0033](../adr/0033-folia-global-region-and-mapping-agnostic-bridge.md)。

## 1. 背景与目标

Folia 没有全局主线程；非区域化工作由 global region 承担，区域化工作仍由多个 ticking region 并行执行。把 Paper 的单值指标直接套到 Folia 会产生错误结论。本功能以 `FOLIA_GLOBAL_REGION` 单独报告 global region 健康度，同时只监测含在线玩家的真实 ticking region，输出独立 region 明细和按世界汇总。

## 2. 需求（要什么）

- 已观测 region 定义为当前或保留期内包含至少一名在线玩家、且已成功采样真实 tick 的 Folia region。
- 每条明细包含世界名、Folia region id、中心区块坐标、在线玩家数、TPS 与 MSPT 的均值/p95/p99、样本数和最后观测时间。
- 每世界输出当前已观测 region 的汇总；全局栏位独立使用 `FOLIA_GLOBAL_REGION` 的 global region `TickData`，不含各 region 的计算负载，也不由 region 明细合成。
- 原验收要求：默认 60 秒无新样本后淘汰 region，可配置；合并/拆分后建新序列，旧序列自然过期。现行枚举实现对消失 id 的处理与原要求有差异（见 §3、§5）。
- 指标必须来自 Folia 原生 `TickData` 报告；不得把 GlobalRegionScheduler 周期或普通异步任务时延伪装成 region 或 global TPS/MSPT。
- `TickData` 的最差 5%/1% 段均值分别映射为 p95/p99，作为近似分位字段；世界汇总不宣称逐 tick 精确分位。
- 范围内：Folia 分流、global region 口径、映射无关 region 身份、滚动统计、命令/Prometheus/Web/FR-08 展示、真机验收。
- 不做：无在线玩家 region 的全量明细发布、永久 region 历史、把多个 region 合成伪全局 TPS、把 global region 健康度解释为整机负载。

## 3. 设计（怎么做）

- 全局采样器调用 `RegionizedServer.getGlobalTickData()`，读取 1m/5m/15m 原生报告；TPS 取 `tpsData().segmentAll()`，MSPT avg/p95/p99 分别取 `timePerTickData()` 的全部/最差 5%/最差 1% 段均值，source 固定为 `FOLIA_GLOBAL_REGION`。该行只描述 global region，不包含普通 region 计算负载。
- `ThreadedRegionizer.computeForAllRegions` 枚举所有 region 并采集 `RegionStats` 计数。无玩家区域仍参与世界计数与存活判断，但不计算中心区块或生成 1m `TickData` 报告；有玩家区域在枚举结束后读取报告。首次观测须有玩家且中心坐标可用；已有序列可在坐标短暂缺失时沿用旧坐标。普通 region 的 TPS/MSPT 与全局 MSPT 均按 `SegmentData.count()` 识别最差 5%/1% 段，样本数相等时保留访问器顺序，不改变全局 TPS 的三个时间窗口。
- 全局 1、5、15 分钟窗口及活跃区域的 1 分钟窗口均由 `FoliaTickReports` 读取。它在调度句柄锁内复制不可变的 `TickTime` 引用并读取当前 tick，随后在独立的 `TickData` 上调用原生 `generateTickReport`。合并样本、排序和计算分位段在锁外执行。若内核的窗口字段或当前 tick 读取方法不兼容，沿用采样链路的告警和熔断策略。
- 枚举读锁内固定区域标识、统计和调度句柄。有玩家的区域每轮复制非空 section 位图字及其原点，释放读锁后再展开坐标，按有符号 Z、X 的顺序选出下标为 `size / 2` 的区块。位图按本轮实际内容读取，同 id、同区块数量的移动也会更新中心。每次枚举独占缓冲，单个读取器最多保留一组共 512 KiB 的原始数组，不保存内核对象或跨轮坐标。未知字段布局在锁外调用原生中心，避免 `getOwnedChunks()` 重入同一把 `StampedLock`。没有区块时保留本轮计数，中心为空。外部回调在锁外执行。
- `FoliaRegionTickBuffer` 按运行期 region id 保存状态；首次观测或中心区块变化时分配递增的 `regionSequence`，同 id 的新序列替换旧状态。仍被枚举到但已无玩家的 region 停止刷新，距 `lastSeenMs` 超过 `folia.observed-region-expire-seconds` 后自然过期。合并、拆分或卸载后若 id 从本轮枚举消失，`retainAlive` 直接移除，不等保留期。枚举路径只做有界内存更新，不调度 IO、不遍历玩家。
- 世界汇总只对当前已观测 region 的代表值计算，空样本不产生数值；不得把多个 region 的数据回填 `TickSample` 的 global 行。
- `FoliaRegionBridge` 集中解析 Bukkit 世界句柄、`regioniser` 和中心区块坐标：优先已知成员名，未知映射按结构兜底并按类缓存；字节码不引用 `net/minecraft`。解析失败抛 `FoliaRegionAccessError`，采样循环一次熔断并输出中文 WARN。
- 对外模型显式包含 `foliaRegionId`、`regionSequence` 与 `observed=true`；该方案不依赖全局线程。无玩家的 region 不新建或刷新明细，已观测的旧值按上述规则保留或移除。
- 架构决策见 [ADR-0033](../adr/0033-folia-global-region-and-mapping-agnostic-bridge.md) 与 [ADR-0023](../adr/0023-folia-current-region-identity.md)；后者继续约束 region 身份语义，并取代保留历史的 ADR-0020。

## 4. 任务拆分

- [x] 完成 TickData 段均值映射、region 变更隔离、过期、世界汇总和 global 行不回填的单元测试。
- [x] 实现 `ThreadedRegionizer` 枚举、映射无关桥接与玩家数门控。
- [x] 接入 global/ per-region 原生 TickData 报告，采集路径只做有界内存更新。
- [x] 扩展指标模型、FR-08、`/probe tps`、Prometheus 与 Web，并固定 `FOLIA_GLOBAL_REGION` source。
- [x] 用 mc-testkit Folia 场景让两个协议 bot 进入隔离 region，在一个 region 施加受控负载并验证隔离，同时断言 global source。
- [x] 同步 ADR-0033、PRD、ARCHITECTURE、README 与配置说明；API 数据模型 KDoc 为字段权威来源。

## 5. 验收标准

- **历史验收通过（2026-08-27）**：`e2eFoliaObservedRegionsWithBot` 在 Folia 1.21.4 + JDK 21 启动同一 ServerProbe jar，以两个真实协议 bot 形成 target/control 两个 region。当时的进程结果为 `targetRegionId=0`、`controlRegionId=8`、`targetP95Delta=10.938ms`、`controlP95Delta=-2.8858ms`、`loadRuns=118`、`expired=true`、`status=PASS`。
- **现行 FR-08 真实读取**（全局行由原 N/A 改为 PR #102 的原生健康度）：E2E 通过 `ServerProbeAPI.read().latestSnapshot()` 读取 `tick.source=FOLIA_GLOBAL_REGION`、`observedRegions` 与 `observedRegionWorlds`，要求两条稳定的 `observed=true` 明细、世界汇总及 global tick 字段真实可用（启动瞬态或桥接熔断才允许 null）；不得把 region 值回填全局。
- **命令**：同一真实 Folia 场景执行 `probe tps` 烟测成功；命令显示 `FOLIA_GLOBAL_REGION` 的全局 TPS/MSPT 健康度（不含各 region 计算负载），并追加世界汇总及每个 region 的真实 id、序号、坐标和近似分位值。
- **Prometheus**：`PrometheusTextFormatterTest` 断言全局 `tps`/`mspt_seconds` 使用 global sampler 的值且采样失败不导出，同时独立导出 `serverprobe_folia_observed_region_*` 与 `serverprobe_folia_observed_world_*`。
- **Web**：`WebPanelHtmlTest` 断言总览渲染 global region 健康度及“不含各 region 计算负载”说明、世界汇总、region 明细、真实 id 与 HTML 转义；无值时才显示 N/A。
- **统计与生命周期**：`FoliaRegionTickBufferTest` 分别覆盖无玩家排除、停止刷新后自然过期、消失 id 清理、中心区块变化后的新序列、TickData 段均值映射和世界汇总。消失 id 的即时清理不等于旧序列按保留期自然过期，仍需对照原要求单独核验。分段次序与新增导出字段的复验见[区域数据面规格](folia-region-data-export.md)。

可复验命令：

```powershell
.\gradlew.bat :platform:platform-bukkit:test --tests '*FoliaRegionTickBufferTest' --no-daemon --console=plain
.\gradlew.bat :project:core:test --tests '*PrometheusTextFormatterTest' --tests '*WebPanelHtmlTest' --no-daemon --console=plain
.\gradlew.bat e2eFoliaObservedRegionsWithBot --no-daemon --console=plain
```

## 6. 风险 / 待定

- Folia 内部 region 身份、`TickData` 和映射成员不是稳定公共 API；`FoliaRegionBridge` 只承受世界句柄/regionizer/中心区块的最小运行时解析，解析失败不得伪造坐标、global 值或 region 统计。Folia 新版本须重跑 Mojang/Spigot reobf 真实 E2E 与字节码门禁，不是当前 FR-12 的未完成项。
- region id 只在当前服务器进程内有效，中心区块会随合并/拆分变化；对外排查应同时使用 `server instance + world + foliaRegionId + regionSequence`，中心区块仅作辅助定位。
- v0.3.0 的交付记录及当时的双 bot 验收保留。它们不能证明后续枚举实现的移除时机或最差分段次序；后续变更以[区域数据面规格](folia-region-data-export.md)的专项验收为准。
