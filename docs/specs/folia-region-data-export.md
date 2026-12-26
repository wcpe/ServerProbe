# 功能规格：Folia 区域数据面完善与面板导出

> 状态：已完成（已随 v0.9.0 发布；命令逐字段自动断言与消失区域保留期差异待补）　·　关联 PRD：FR-49（增强已交付 FR-12）　·　分支：feature/fr-49-folia-region-export

> **现行口径（2026-12-17，ADR-0033）**：Folia 全局栏位使用 `FOLIA_GLOBAL_REGION` 的 global region 原生 `TickData` 健康度（不含各普通 region 的计算负载），region 序列指标绝不得回填或伪装进全局行。`TickData` 最差 5%/1% 段均值按 `SegmentData.count()` 归位为 p95/p99：样本数较大的分段对应最差 5%，较小的分段对应最差 1%，计数相等时保持服务端返回顺序；两者均属于近似分位语义。实现为映射无关的 `platform-bukkit-folia` 单模块：`FoliaRegionReaderImpl` 编译期绑定 `threadedregions` 补丁类型，`FoliaRegionBridge` 运行时解析 `net.minecraft` 接触点并按类缓存，字节码无映射类名、不再有编译期桩或按映射系的变体模块。详见 [ADR-0033](../adr/0033-folia-global-region-and-mapping-agnostic-bridge.md)。

## 1. 背景与目标

FR-12 已交付 Folia 已观测 region 的 TPS/MSPT/玩家数导出（命令、Prometheus、Web、API 快照），但下游 JianManager（JM FR-583）要按 region 钻取实体/区块等明细时，现有导出字段不足，且 MCP 深诊通道（FR-15~48 系列）未暴露 region 级数据。本规格补齐 region 级数据面，让面板消费方获得稳定、文档化、可钻取的 region 字段集。属 P1。

## 2. 需求（要什么）

- 在现有 observed-region 滚动窗口基础上，每 region 增加可获得的明细字段：区块数（区块持有/加载计数）、实体计数（如 Folia 内部统计可取得时）、线程归属标识；逐项审计 `TickRegionData`/`RegionStats` 在编译可见与最小反射层内能稳定拿到什么，拿不到的字段显式驳回并记录原因。
- 同一组 region 明细字段必须在四个通道一致暴露：API 快照模型、Prometheus `/metrics`、MCP 深诊工具（新增或扩展 region 查询工具）、`/probe tps` 命令输出。
- 导出字段命名与语义文档化进 `docs/API.md`（或既有指标文档位），包括单位、聚合口径（avg/p95/p99 或瞬时值）、过期语义（沿用 FR-12 的 region 保留期淘汰）。
- Folia 全局栏位使用 `FOLIA_GLOBAL_REGION` 的 global region `TickData` 健康度（不含各 region 的计算负载）；region 序列指标不得回填或伪装进全局行，非 Folia 平台不得出现 region 序列指标。
- 范围内：region 明细字段补齐、四通道一致导出、字段文档化、Folia 真机 e2e 双 region 场景扩展验收。
- 不做（范围外）：region 历史持久化到 SQLite、为无在线玩家的 region 新增枚举或全量明细发布、伪全局聚合指标、JianManager 侧展示实现（那是 JM FR-583）。

## 3. 设计（怎么做）

- 复用 `FoliaObservedRegionService` 的周期枚举与 `FoliaRegionTickBuffer`。每个 region 直接读 `RegionStats` 的玩家、实体和区块计数，仅为有玩家的区域生成原生 1 分钟 tick 报告；新增字段只做常量时间更新，不新增调度任务，不逐 tick 扫描实体列表。全世界统计可包含无玩家区域，但不为无玩家区域新建已观测明细。
- 区分两种移除：仍在枚举中但已无玩家的 region 停止刷新，距最后观测超过保留期后淘汰；合并、拆分或卸载后不再枚举到的 id 由 `retainAlive` 直接移除。后者与原规格「消失后自然过期」的差异须单独核验，不能用玩家离场测试替代。
- 映射接触点沿用 ADR-0033 的裁决：只有 Bukkit 世界句柄、`regioniser` 和中心区块坐标等 `net.minecraft` 接触点进入 `FoliaRegionBridge` 运行时解析，查找结果按运行时类缓存；`threadedregions`、`TickData`、`RegionStats` 等可在编译期静态拿到的类型禁止反射。
- Prometheus 指标命名沿用 `serverprobe_folia_observed_region_*` 前缀；区域用世界、id、序号和坐标等标签区分，TPS/MSPT 通过 `quantile` 标签区分 `avg`、`p95`、`p99`，命名进文档后冻结。
- MCP 从 `server_status` 的 `latestMetricSnapshot.server.observedRegions` 和 `observedRegionWorlds` 读取明细与汇总，字段与 API 快照对应，不假设存在独立 region 工具。字段与单位见 [API](../API.md)。

## 4. 任务拆分

- [x] 审计 Folia 内部可稳定取得的 region 级字段（实体/区块/线程归属），实体与区块按 `RegionStats` 导出，线程归属因合并/拆分不稳定而驳回。
- [x] 扩展明细与世界汇总模型，接入 API 快照、Prometheus、MCP 和 `/probe tps`；在 API 文档列出字段及单位。
- [x] 全局 MSPT、region TPS/MSPT 最差分段按 `SegmentData.count()` 归位；双区夹具增加同一快照的 API、`/metrics`、MCP 逐字段比较。
- [x] 2026-12-21 修复后 `e2eFoliaObservedRegionsWithBot` 双区真机 52/52 断言通过：同一快照的 API、`/metrics` 和 MCP 逐字段一致；另人工核对了 `/probe tps` 的真实双区输出。
- [ ] 补齐命令输出的逐字段自动断言；现有夹具只断言命令执行成功，人工核对不计入 52 项。正式候选制品仍须复验四个通道。
- [ ] 核验新增计数的统计与生命周期、合并/拆分后旧序列的保留期差异和采样路径 JFR；同步 PRD、架构、API 与 CHANGELOG 后按发布结果登记。

**历史证据**：PR #93（`7183662`）记录双 bot、双 region 的 API 计数断言；PR #102（`2997306`）记录 Folia 1.20.1 Spigot 映射真机的 `observedRegions` 与 `FOLIA_GLOBAL_REGION`。这些记录不属于本轮，也未证明分段次序或四通道逐字段一致。修复前 `fe2a1b52` 的双区场景虽通过，固定样本仍复现最差两段颠倒。

## 5. 验收标准

- Folia 真机 E2E（mc-testkit 双 region bot 场景）PASS：对 target/control 两区逐字段核对 API 快照、`/metrics`、MCP `server_status` 与 `/probe tps` 的玩家、实体、区块、样本数及 TPS/MSPT 均值和近似分位，注意 Prometheus 的 MSPT 单位为秒、命令有显示精度。正式发布还须通过[完整 E2E 门禁](../../.github/workflows/e2e.yml)。
- 既有 FR-12 验收不回退：`FOLIA_GLOBAL_REGION` source 与 global region 健康度、全局行不回填 region 数据、过期淘汰、regionSequence 单调性及按 `SegmentData.count()` 归位的 p95/p99 近似语义单测全绿。
- 导出字段清单（名称、单位、口径、过期语义）在文档中可查，且与实现逐字一致。
- 新增反射点逐一过禁反射判据（必要例外+缓存+失败可诊断）；热路径无新增分配热点（JFR 抽查 region 枚举采样路径帧占比无异常放大）。
- 单元测试含 `@DisplayName` 中文名，覆盖新字段的统计、汇总与生命周期。

## 6. 风险 / 待定

- Folia 内部 region 统计字段不是稳定公共 API，版本升级可能失效——驳回项与反射失败降级（不发布虚假值、中文 WARN）必须逐字段定义。
- 实体计数若只能近似或采样获得，口径必须在文档明确标注，不得伪装成精确值。
- MCP 工具面若与 FR-50 的深钻契约审计重叠（region 钻取工具本身属深钻通道），边界以「本 FR 只保证 region 数据出现在 MCP，契约稳定性审计归 FR-50」划分。
