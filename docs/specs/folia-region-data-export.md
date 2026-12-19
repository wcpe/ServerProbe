# 功能规格：Folia 区域数据面完善与面板导出

> 状态：开发中　·　关联 PRD：FR-49（增强已交付 FR-12）　·　分支：feature/fr-49-folia-region-export

> **现行口径（2026-12-17，ADR-0033）**：Folia 全局栏位使用 `FOLIA_GLOBAL_REGION` 的 global region 原生 `TickData` 健康度（不含各普通 region 的计算负载），region 序列指标绝不得回填或伪装进全局行。`TickData` 最差 5%/1% 段均值映射为 p95/p99，属于近似分位语义。实现为映射无关的 `platform-bukkit-folia` 单模块：`FoliaRegionReaderImpl` 编译期绑定 `threadedregions` 补丁类型，`FoliaRegionBridge` 运行时解析 `net.minecraft` 接触点并按类缓存，字节码无映射类名、不再有编译期桩或按映射系的变体模块。详见 [ADR-0033](../adr/0033-folia-global-region-and-mapping-agnostic-bridge.md)。

## 1. 背景与目标

FR-12 已交付 Folia 已观测 region 的 TPS/MSPT/玩家数导出（命令、Prometheus、Web、API 快照），但下游 JianManager（JM FR-583）要按 region 钻取实体/区块等明细时，现有导出字段不足，且 MCP 深诊通道（FR-15~48 系列）未暴露 region 级数据。本规格补齐 region 级数据面，让面板消费方获得稳定、文档化、可钻取的 region 字段集。属 P1。

## 2. 需求（要什么）

- 在现有 observed-region 滚动窗口基础上，每 region 增加可获得的明细字段：区块数（区块持有/加载计数）、实体计数（如 Folia 内部统计可取得时）、线程归属标识；逐项审计 `TickRegionData`/`RegionStats` 在编译可见与最小反射层内能稳定拿到什么，拿不到的字段显式驳回并记录原因。
- 同一组 region 明细字段必须在四个通道一致暴露：API 快照模型、Prometheus `/metrics`、MCP 深诊工具（新增或扩展 region 查询工具）、`/probe tps` 命令输出。
- 导出字段命名与语义文档化进 `docs/API.md`（或既有指标文档位），包括单位、聚合口径（avg/p95/p99 或瞬时值）、过期语义（沿用 FR-12 的 region 保留期淘汰）。
- Folia 全局栏位使用 `FOLIA_GLOBAL_REGION` 的 global region `TickData` 健康度（不含各 region 的计算负载）；region 序列指标不得回填或伪装进全局行，非 Folia 平台不得出现 region 序列指标。
- 范围内：region 明细字段补齐、四通道一致导出、字段文档化、Folia 真机 e2e 双 region 场景扩展验收。
- 不做（范围外）：region 历史持久化到 SQLite（属 FR-50 审计范围另行裁定）、无在线玩家 region 的枚举、伪全局聚合指标、JianManager 侧展示实现（那是 JM FR-583）。

## 3. 设计（怎么做）

- 复用 FR-12 的 `ObservedRegionTracker` 滚动窗口与 `FoliaInternalRegionIdentityAdapter` 最小反射层：新增字段的采集点只在既有 per-region TickStart/TickEnd 事件路径做常量时间内存更新，不新增调度任务、不在热路径遍历实体列表（禁止 per-tick 全实体扫描——实体计数只能来自 Folia 内部已有计数或抽样，设计时逐字段论证成本）。
- 映射接触点沿用 ADR-0033 的裁决：只有 Bukkit 世界句柄、`regioniser` 和中心区块坐标等 `net.minecraft` 接触点进入 `FoliaRegionBridge` 运行时解析，查找结果按运行时类缓存；`threadedregions`、`TickData`、`RegionStats` 等可在编译期静态拿到的类型禁止反射。
- Prometheus 指标命名沿用 `serverprobe_folia_observed_region_*` 前缀；新增 gauge 带 world/region 标签，瞬时值不加聚合后缀，聚合值带分位后缀，命名进文档后冻结。
- MCP 侧扩展 `WorldDetailProvider` 或新增 region 工具，输出结构与 API 快照模型同构，字段名一一对应。
- 架构决策如需新增（如实体计数的采集策略取舍）：写 `docs/adr/XXXX-folia-region-entity-count.md` 占位名，真号落地时统一分配。

## 4. 任务拆分

- [ ] 审计 Folia 内部可稳定取得的 region 级字段（实体/区块/线程归属），逐项给出「可导出/驳回」结论与理由（spec 评审时出示，实现时落到设计注释或 ADR）。
- [ ] 数据模型与滚动窗口扩展：新增字段进 observed-region 明细与世界汇总，单测覆盖统计与过期语义。
- [ ] 四通道一致导出：API 快照、Prometheus、MCP 工具、命令输出。
- [ ] 字段命名与口径文档化。
- [ ] 扩展 `e2eFoliaObservedRegionsWithBot` 双 region 真机场景：逐字段断言新明细在四个通道一致出现。
- [ ] 文档同步：PRD 状态、ARCHITECTURE、API 文档、CHANGELOG 末尾追加。

## 5. 验收标准

- Folia 真机 e2e（mc-testkit 双 region bot 场景）PASS：target/control 两 region 的新增明细字段在 API 快照与 `/metrics` 两侧逐字段可断言，MCP region 工具输出同构数据。
- 既有 FR-12 验收不回退：`FOLIA_GLOBAL_REGION` source 与 global region 健康度、全局行不回填 region 数据、过期淘汰、regionSequence 单调性及 p95/p99 近似语义单测全绿。
- 导出字段清单（名称、单位、口径、过期语义）在文档中可查，且与实现逐字一致。
- 新增反射点逐一过禁反射判据（必要例外+缓存+失败可诊断）；热路径无新增分配热点（JFR 抽查 region 事件路径帧占比无异常放大）。
- 单元测试含 `@DisplayName` 中文名，覆盖新字段的统计、汇总与生命周期。

## 6. 风险 / 待定

- Folia 内部 region 统计字段不是稳定公共 API，版本升级可能失效——驳回项与反射失败降级（不发布虚假值、中文 WARN）必须逐字段定义。
- 实体计数若只能近似或采样获得，口径必须在文档明确标注，不得伪装成精确值。
- MCP 工具面若与 FR-50 的深钻契约审计重叠（region 钻取工具本身属深钻通道），边界以「本 FR 只保证 region 数据出现在 MCP，契约稳定性审计归 FR-50」划分。
