# MCP 深钻工具契约（FR-50）

> 本文档是面板类消费方（如 JianManager）钻取数据的**稳定契约**。文档化后的字段名与语义冻结，变更须走新 ADR。未列出的其余工具（arthas 系列、工件传输等）以 `tools/list` 返回的 `outputFields` 自描述为准；arthas 透传型输出不冻结格式。

## 钻取需求审计结论（四类场景逐项）

| 场景 | 现有通道 | 结论 |
| --- | --- | --- |
| 线程明细检索 | `thread_top` / `thread_dump` / `thread_deadlocks` | **落实**：本批次补 `nameContains`/`state` 过滤参数 |
| 玩家诊断细项 | `player_lookup`（位置/血量/背包/区块/最近事件） | **落实**：本批次补 `ping` 延迟字段；发包量走取证查询按玩家过滤，不重复建 |
| 取证分页查询 | SQLite 存储 + Web 面板查询页 | **落实**：本批次新增 `network_forensics_query`/`network_forensics_status` MCP 工具，并给查询模型补 `channel` 频道过滤 |
| 日志检索 | `log_tail` / `log_search`（关键字+游标分页） | **落实**：本批次补 `level` 级别过滤参数 |
| 结构化 JVM/服务器状态 | `server_status` | 已有，无需变更 |
| arthas 系列输出 | `arthas_*` | **驳回（冻结格式）**：半结构化透传文本，契约化包装收益低于失真风险；消费方按文本展示 |

平台差异：`player_lookup` 仅 Bukkit 系注册 provider，代理端返回结构化「平台不支持」；`network_forensics_*` 依赖 `network-forensics.enabled` 或运行期 `/probe forensics on`，未启用时查询返回空页、状态工具报告 `available=false` 与中文原因。

## 1. network_forensics_query（游标分页查询网络包取证）

**参数**：

| 参数 | 类型 | 必填 | 语义 |
| --- | --- | --- | --- |
| `sinceMs` | number | **是** | 时间范围下界 epoch 毫秒（含），防全表扫描 |
| `untilMs` | number | **是** | 时间范围上界 epoch 毫秒（含） |
| `direction` | string | 否 | `INGRESS`/`EGRESS` 精确过滤（大小写不敏感） |
| `packetType` | string | 否 | 包类型精确过滤 |
| `channel` | string | 否 | Plugin Message 频道精确过滤（仅插件消息包携带） |
| `playerUuid` / `playerName` / `ip` | string | 否 | 精确过滤 |
| `cursorCapturedAtMs` + `cursorId` | number | 否 | 翻页游标，**必须成对**回传上一页响应的 `nextCursor*` |
| `limit` | number | 否 | 单页条数 1–100，默认 50 |

**返回**：`count`（本页条数）、`records`（按捕获时间倒序）、`hasNextPage`、`nextCursorCapturedAtMs`、`nextCursorId`（无下一页为 null）。

**record 字段（冻结）**：`id`、`capturedAtMs`、`direction`、`playerUuid`、`playerName`、`ip`、`packetType`、`channel`、`length`（原始完整包长）、`sha256`（载荷摘要小写 hex）、`payloadBase64`（白名单命中载荷，未捕获为 null）、`payloadSaved`、`payloadTruncated`。

**分页语义**：首页不传游标；翻页原样回传上一页 `nextCursorCapturedAtMs`/`nextCursorId`；`hasNextPage=false` 即末页。空页（无记录）合法，`count=0` 且 `records=[]`。

**错误语义**：缺 `sinceMs`/`untilMs`、非法 `direction`、`limit` 越界（1–100 外）→ 中文校验错误。

## 2. network_forensics_status

无参数。返回 `available`（bool）、`unavailableReason`（可用时 null）、`droppedRecords`（队列满丢弃计数）。

## 3. thread_top / thread_dump（线程明细检索）

**共有可选过滤参数**（可叠加，均缺省不过滤）：

| 参数 | 语义 |
| --- | --- |
| `nameContains` | 线程名子串过滤，大小写不敏感 |
| `state` | 线程状态精确过滤（`RUNNABLE`/`TIMED_WAITING`/`WAITING`/`BLOCKED` 等 JVM `Thread.State` 名，大小写不敏感） |

`thread_top` 返回 `available` + `threads`（`id`/`name`/`state`/`cpuTimeNanos`，按 CPU 时间倒序，有界）；`thread_dump` 返回 `threads`（含 `stack`/`lockName`/`lockOwner*`）+ `truncated`。`thread_deadlocks` 无参数。

## 4. log_tail / log_search（日志检索）

共有过滤参数：`keyword`（大小写不敏感子串）、**`level`（新增）**——级别过滤匹配 `/LEVEL]` 或 `/LEVEL:` 格式（覆盖 `[thread/INFO]:` 与 `[main/WARN]` 两种常见日志格式），大小写不敏感；自定义格式不匹配时按不命中处理。

`log_tail`：`lines`（默认 200，上限 256）；返回 `lines`（`lineNumber`/`text`）+ `truncated` + `lineNumbersExact`。
`log_search`：`keyword` **必填**、`sinceOffset`（字节游标）、`maxLines`（默认 100，上限 256）；返回 `hits`（`offset`/`text`）+ `nextOffset` + `truncated`。**分页语义**：下次调用把 `nextOffset` 作为 `sinceOffset` 回传。

## 5. player_lookup（玩家诊断）

参数 `name`/`uuid` 至少其一。返回字段含 `online`/`world`/`location`/`gameMode`/**`ping`（新增，延迟毫秒，平台不支持为 null）**/`health`/`foodLevel`/`xpLevel`/`inventory`/`enderChest`/`equipment`/`chunk`/`recentActivity`/`reason`。隐私边界：仅单次返回，不落盘不进监控。
