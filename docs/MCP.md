# MCP 深钻工具契约（FR-50）

> 本文档是面板类消费方（如 JianManager）钻取数据的**稳定契约**。文档化后的字段名与语义冻结，变更须走新 ADR。未列出的其余工具（arthas 系列、工件传输等）以 `tools/list` 返回的 `outputFields` 自描述为准；arthas 透传型输出不冻结格式。
>
> 验收方式：本文列出的字段与语义由 `e2e/mcp-harness-common` 的消费契约断言逐条核对（解析 `result.content[0].text` 后断言，而不是只检查响应含 `result`），在 Paper、Paper Java 21、Folia、Spigot、BungeeCord、Velocity 六平台真机运行。

## 资源限制与调用结果

- MCP、Web、Prometheus 各自最多 4 个工作线程、8 个排队请求。MCP HTTP 请求体最多 2 MiB；工作线程接手后，读取请求头和请求体共用 5 秒期限，不计入工具执行时间。过载或读超时时连接可能直接关闭；不要据此自动重试有副作用的操作。
- 启动本地 MCP 监听时，若托管模式在登记阶段回撤监听，启动命令返回失败，不影响已运行的插件桥。
- 启用审计时，HTTP 和插件桥在执行工具前预留审计容量。在途调用、排队和写入中的记录合计最多 256 条。预留失败时不执行工具，返回 JSON-RPC 错误 `-32000`。已受理的记录由审计线程写入。仅停止 HTTP 或仅停桥不会关闭另一条通道使用的审计；最后一个使用方退出后停止接单，最终停服时最多等待 5 秒排空。
- Arthas 同步和异步任务共享执行池，最多排队 16 项。异步任务记录最多 256 条，含未过保留期的终态。若队列、记录或输出预算不足，异步提交可返回 `state=FAILED`、空 `taskId` 和原因；此时不要继续轮询。部分工具将失败映射为 `available=false`。
- 输出按实际追加字符计量，所有任务共享的字符额度为「单任务字符上限 × 并发数」与「JVM 最大堆字节数 ÷ 8」的较小值。读输出时检查 `truncated`，不要把额度当作实际内存用量。
- 排队中即可超时或取消；成功、失败、超时、取消均为终态，之后取消只返回已有状态。取消和超时表示停止等待并尝试中断，不保证已发生的副作用被撤销。

## 钻取需求审计结论（四类场景逐项）

| 场景 | 现有通道 | 结论 |
| --- | --- | --- |
| 线程明细检索 | `thread_top` / `thread_dump` | **落实**：名称、状态过滤；排名按累计 CPU 时间倒序。**不提供** CPU 占比过滤：单次读数没有采样区间，不能换算成占比 |
| 玩家诊断（Bukkit 系） | `player_lookup` | **落实**：返回当前 `ping`；按玩家筛选取证记录可查看已捕获的包。**不提供**逐人历史延迟分布或总发包量：当前值不是时间序列，取证记录也不是全量计数器 |
| 玩家诊断（BungeeCord / Velocity） | `player_lookup` | **不提供**在线玩家明细：代理端没有后端的世界、位置和背包上下文，返回 `available=false` 和 `reason` |
| 取证分页查询 | `network_forensics_query` / `network_forensics_status` | **落实**：按时间、方向、包类型、频道和玩家等条件查询 SQLite，使用捕获时间与记录 id 组成的游标 |
| 日志检索 | `log_tail` / `log_search` | **落实**：关键字和级别过滤，搜索支持字节游标。**不提供**按时间窗过滤：日志格式不统一，字节偏移不代表时间 |
| 结构化 JVM/服务器状态 | `server_status` | 已有，无需变更 |
| arthas 系列输出 | `arthas_*` | **驳回（冻结格式）**：半结构化透传文本，契约化包装收益低于失真风险；消费方按文本展示 |

**托管模式**默认不监听本地端口；`mcp.enabled=true` 时可经插件桥 `core.mcp` 调用。仅在实例本机显式设置 `mcp.managed-loopback-enabled=true` 且 `mcp.host` 为回环地址时，才允许额外启动本机 MCP 监听。该开关不能远程下发，也不会开启 Prometheus 或 Web。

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

**返回**：`count` 等于本页 `records` 的长度，不是匹配总数；记录按 `capturedAtMs` 降序，同一毫秒内按 `id` 降序。不返回 `items` 或 `total`。

**record 字段（冻结）**：`id`、`capturedAtMs`、`direction`、`playerUuid`、`playerName`、`ip`、`packetType`、`channel`、`length`（原始完整包长）、`sha256`（载荷摘要小写 hex）、`payloadBase64`（白名单命中载荷，未捕获为 null）、`payloadSaved`、`payloadTruncated`。

**分页语义**：首页不传游标。仅当 `hasNextPage=true` 时保留原筛选条件，将 `nextCursorCapturedAtMs`、`nextCursorId` 分别作为 `cursorCapturedAtMs`、`cursorId` 回传。非空页的游标取自末条记录，**末页也可能有游标**，以 `hasNextPage=false` 停止。空页返回 `count=0`、`records=[]`、`hasNextPage=false`，两项游标为 null。

**错误语义**：缺少或无法解析时间边界、`direction` 非法会报中文校验错误。SQLite 查询还校验时间范围不得倒置、`limit` 在 1–100 之间且游标成对。未挂载存储时可直接返回空页，不应依赖空页来判断参数是否合法。

## 2. network_forensics_status

无参数。返回 `available`（布尔值，当前是否可采集写入）、`unavailableReason`（不可用原因，可用时为 null）和 `droppedRecords`（队列满丢弃计数）。

**停采不等于历史不可读**。`/probe forensics off` 停止接收新记录；即使以 `network-forensics.enabled=false` 重启，只要已有库可读，仍可查询保留期内已入库的记录，此时 `available=false`。没有可读库或查询失败时也可能返回空页；不要用 `available` 判断有无历史记录。

## 3. thread_top / thread_dump（线程明细检索）

**共有可选过滤参数**（可叠加，均缺省不过滤）：

| 参数 | 语义 |
| --- | --- |
| `nameContains` | 线程名子串过滤，大小写不敏感 |
| `state` | 线程状态精确过滤（`RUNNABLE`/`TIMED_WAITING`/`WAITING`/`BLOCKED` 等 JVM `Thread.State` 名，大小写不敏感） |

`thread_deadlocks` 仅在请求时扫描，不要求开启 debug。不要将该工具加入常规状态轮询。普通 JVM 快照在无检测结果时用 -1 表示未知。

`gc_snapshot`、`jvm_flags`、`jvm_memory`、`thread_allocations`、`jfr_recordings` 可按需读取 JVM 数据。使用 `jfr_start`、`jfr_dump` 和 `jfr_stop` 管理录制时，请核对任务结果和录制编号。参数范围与降级行为见 [JVM 与 JFR 诊断](specs/gc-jfr-detail.md)。

`thread_top` 成功时返回 `available=true` 和 `threads`（`id`/`name`/`state`/`cpuTimeNanos`），按累计 CPU 时间倒序，最多 128 条；JVM 不支持或未启用线程 CPU 时间时返回 `available=false` 和 `reason`。`thread_dump` 返回 `threads`（含 `stack`/`lockName`/`lockOwnerId`/`lockOwnerName`，最多 128 个线程、每线程 64 帧）和 `truncated`（按 JVM 线程总数是否超过上限判断）。`thread_deadlocks` 无参数。

## 4. log_tail / log_search（日志检索）

共有过滤参数：`keyword`（大小写不敏感子串）、**`level`（新增）**——级别过滤匹配 `/LEVEL]` 或 `/LEVEL:` 格式（覆盖 `[thread/INFO]:` 与 `[main/WARN]` 两种常见日志格式），大小写不敏感；自定义格式不匹配时按不命中处理。

- `log_tail`：先取末尾 `lines` 行（默认 200，限制为 1–256），再过滤；返回 `file`、`lines`（`lineNumber`/`text`）、`truncated` 和 `lineNumbersExact`。
- `log_search`：`keyword` 必须非空。自 `sinceOffset`（默认 0，限制在文件字节范围内）起搜索，最多返回 `maxLines` 条命中（默认 100，限制为 1–256）。返回 `file`、`hits`（命中行起始字节 `offset` 与 `text`）、`nextOffset` 和 `truncated`，无总量字段。
- **续读**：`nextOffset` 是本次扫描停止处的字节偏移，不是行号或命中数。即使 `hits=[]` 也可能前进；将它原样作为下次的 `sinceOffset`，读到文件尾后停止，文件增长时可继续。`truncated` 表示达到单次扫描上限（64 MiB 或 10 万行），仅达到 `maxLines` 不会置位，不能用它判断是否还有命中。
- 工具已注册但日志不可用或读取失败时返回 `available=false` 和 `reason`，不同于成功读取但无匹配。

## 5. player_lookup（玩家诊断）

参数 `name`/`uuid` 至少其一，传入 `uuid` 时必须为合法 UUID。Bukkit 系返回字段含 `name`/`uuid`/`online`/`world`/`location`/`gameMode`/`ping`（当前延迟，毫秒，无法取得为 null）/`health`/`foodLevel`/`saturation`/`xpLevel`/`inventory`/`enderChest`/`equipment`/`chunk`/`recentActivity`/`reason`。离线返回 `online=false`，与代理端不支持明细的 `available=false` 不同。隐私边界：仅单次返回，不落盘不进监控。
