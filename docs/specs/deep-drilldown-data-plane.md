# 功能规格：面板深钻对接数据面补齐

> 状态：已完成（已随 v0.9.0 发布；字段级过滤命中与跨页验收已于 2026-12-22 在六平台 MCP 场景真机通过）　·　关联 PRD：FR-50　·　分支：feature/fr-50-drilldown-data-plane

## 1. 背景与目标

JianManager 实例详情页通过 ServerProbe 的 Prometheus `/metrics` 与 MCP 工具钻取数据（JM FR-582）。本规格从面板消费方的角度审计字段、过滤、分页和平台差异，补齐缺口并明确哪些语义可以稳定依赖。属 P1。

## 2. 需求（要什么）

- 产出**钻取需求审计清单**（以 JianManager 实例详情页的钻取场景为锚）：逐场景列出「需要的数据 → 现有通道 → 缺口判定」，四类重点：
  1. 线程明细检索：线程列表/转储是否支持按名称、状态、CPU 占比过滤与排序；
  2. 玩家诊断细项：在线玩家逐人 ping/位置/维度/游戏模式之外还缺什么（如近期延迟分布、发包量）；
  3. 取证分页查询：`network_packet_records` 已有 SQLite 持久化，查询通道是否支持时间范围/方向/频道/玩家过滤与分页，避免全表拉取；
  4. 日志检索：日志 tail/检索是否支持按级别、关键字、时间窗过滤。
- 清单每一项只有两个归宿：**落实**（补通道/补字段/补参数）或**明确驳回**（写明技术理由，如平台不支持、成本不可接受），不允许悬空。
- 落实项的对外契约文档化：MCP 工具的参数表、返回字段、分页语义（游标或 offset、页大小上限、是否返回总量）、错误语义，由 `docs/API.md` 链接到 [MCP 契约](../MCP.md)。
- 契约稳定性：文档化后的字段名与语义视为冻结，后续变更须走新 ADR。
- 范围内：审计清单、缺口补齐实现、契约文档化、五平台（paper/folia/velocity/bungee/spigot 或仓内既有 e2e 平台集）真机 e2e 消费路径验证。
- 不做（范围外）：JianManager 侧接入与展示（JM FR-582）、取证数据模型重构、新增诊断能力本身（审计发现缺的是「通道」，不是新建诊断子系统；确需新建能力的记入 PRD 后续 FR 不做进本规格）。

## 3. 设计（怎么做）

- 审计清单与稳定字段以 [MCP 深钻工具契约](../MCP.md) 为准，[API 文档](../API.md) 提供入口。
- 分页原案要求统一 `items`、`total` 和下一页游标，现有接口并未实现该统一结构。取证用 `count`（本页条数）和 `records`，非空末页也可带游标，消费方仅在 `hasNextPage=true` 时将时间与 id 成对传给下一次请求；日志用 `hits` 和 `nextOffset`（下一次扫描的字节偏移）。两者都不返回总量，不能把 `count` 或 `nextOffset` 当作 `total`。
- SQLite 取证查询：复用既有存储层，新增查询方法必须参数化（禁拼接 SQL），时间索引缺失时补迁移（迁移需幂等、可回滚论证进设计）。
- MCP 工具变更遵循既有 `McpToolProviderRegistry`/provider 分包模式，新工具进对应平台 provider，跨平台语义不一致时按平台拆分而非伪造统一。
- 取证停采不等同于历史不可读。已有可读库时，`network_forensics_status` 即使返回 `available=false`，查询仍可返回已入库记录。统一分页或变更已冻结契约须先经 ADR 评审。

## 4. 任务拆分

- [x] 整理线程、玩家、取证、日志四类审计结论，文档化支持的过滤条件、平台差异和返回字段。
- [x] 实现线程名与状态过滤、Bukkit 系玩家 `ping`、日志级别过滤及取证查询与状态工具。取证使用参数化 SQL 和已有时间索引。
- [x] 评审统一分页与总量要求和现有契约之间的差异；实测大表分页性能，必要时补索引迁移。
- [x] 五平台真机按「模拟面板消费」逐平台核对过滤命中、字段名、游标续页和末页语义；不支持项记录平台与原因。
- [ ] 核对 PRD、架构、API、MCP 与 CHANGELOG；正式发布后登记版本。

**2026-12-22 真机结果（逐字段消费断言）**：Paper、Paper Java 21、Folia、Spigot、BungeeCord、Velocity 六个 MCP 场景全部 `status=PASS`。

`e2e/mcp-harness-common` 的 MCP 验收客户端不再以「响应里含 `result`」为判据，而是解析 `result.content[0].text` 的 JSON 后逐字段断言：

- `thread_top` / `thread_dump`：名称过滤后结果为空、状态过滤后每行状态一致、`thread_top` 按 `cpuTimeNanos` 倒序且非负、每行含 `id/name/state`，`thread_dump` 含 `threads/truncated` 与 `stack`；`available=false` 时必须给 `reason`；
- `player_lookup`：Bukkit 系返回 `name/uuid/online` 且 `ping` 字段存在（数值合法或 null），代理端返回 `available=false` + `reason`；非法 UUID 与空查询必须是 JSON-RPC 错误；
- `network_forensics_query` / `network_forensics_status`：`count` 等于本页记录数、记录按捕获时间倒序、每条含 13 个冻结字段、`hasNextPage=false` 时游标为 null；缺时间范围必须被拒绝；状态不可用时须给原因；
- `log_tail` / `log_search`：级别与关键字过滤后的每一行都满足条件、`hits[].offset < nextOffset`、游标续读不回退，缺 `keyword` 必须报错。

Paper 主场景还把这八条契约登记为具名断言（`mcp.*`），结果文件的 `assertions.passed/total` 直接反映断言条数，失败时 `assertions.failed.names` 点名具体契约。

**证据边界**：PR #94（`b749d38`）记录 Paper（含 Java 21）、Folia、Spigot、Velocity、BungeeCord 五平台的线程过滤、日志级别、取证查询及状态调用通过，属于历史记录。本轮修复前候选 `fe2a1b52` 的诊断夹具主要检查调用返回 `result`，Folia MCP 为额外补跑；这些结果不能证明实际过滤内容、玩家字段、跨页无漏重或停采后历史查询均符合契约。

## 5. 验收标准

- 审计清单全项有结论：落实项有实现+测试，驳回项有中文理由，无悬空。
- 契约文档与实际返回逐字一致（e2e 断言抽样核对字段名）。
- 五平台真机 E2E PASS：每平台至少验证线程检索、取证分页、日志检索三条消费路径（平台不支持项按驳回结论跳过并记录）。正式发布还须通过[完整 E2E 门禁](../../.github/workflows/e2e.yml)，不能用门禁代替专项消费断言。
- 分页边界单测：空页/末页/越界/页大小上限行为符合契约；SQL 注入面有参数化测试。
- 既有 MCP 工具不回退：全量单测与既有 e2e 场景全绿。

## 6. 风险 / 待定

- 「玩家诊断细项」的缺口高度依赖平台能力（velocity/bungee 无世界概念），审计时必须按平台分行，不得硬凑统一。
- arthas 类工具的输出是半结构化文本，契约化程度有限——审计时需裁定：包装成结构化契约还是文档注明「透传型、不冻结格式」。
- 取证数据量增长下的分页性能：大表时间范围查询需实测，必要时索引迁移代价写进风险。
