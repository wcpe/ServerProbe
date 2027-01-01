# 运维手册:ServerProbe

> 部署、升级、备份恢复、回滚、排障的操作指南。运维方式变化时更新。
>
> [最新正式版](https://github.com/wcpe/ServerProbe/releases/latest)提供发行 jar 与 `SHA256SUMS.txt`。升级前请查看[更新日志](../CHANGELOG.md)，各版本的真机验收结果见 [Release 工作流](https://github.com/wcpe/ServerProbe/actions/workflows/release.yml)。

---

## 1. 部署

**前置条件**

- 对应版本的 Bukkit 系服务端(CraftBukkit / Spigot / Paper / Folia,1.8 – 1.21.11)或 BungeeCord 代理端。
- 与服务端匹配的 JRE(Java 8+;1.17+ 服务端需 17+,1.20.5+ 需 21+)。ServerProbe 核心为 Java 8 字节码,可被全部 JRE 加载。

**步骤**

1. 将构建出的 `ServerProbe-*.jar` 放入服务端的 `plugins/` 目录(代理端放入 BungeeCord 的 `plugins/`)。
2. 重启服务端,首次启动自动生成默认配置:Bukkit / BungeeCord 为 `plugins/ServerProbe/config.yml`,**Velocity 为 `plugins/serverprobe/config.yml`**(插件数据目录由平台元数据的 id 派生,Velocity 的 `velocity-plugin.json` 中是小写)。
3. 进服执行 `/probe`(或下方健康检查命令)验证插件已加载、命令可用。

> **注意数据目录大小写**:Bukkit / BungeeCord 是 `plugins/ServerProbe/`,Velocity 是 `plugins/serverprobe/`。Linux 文件系统大小写敏感,**位置或大小写写错会静默落到默认配置**(表现为配置不生效,例如 MCP 端点不自启);Windows 本地因文件系统不敏感看不出该差异。

> 从 [GitHub Releases](https://github.com/wcpe/ServerProbe/releases) 下载 `ServerProbe-*.jar` 即可部署；也可自行用 `./gradlew build` 构建，产物位于各模块的 `build/libs/` 下。

**健康检查**

- `/probe health` —— 服务器健康总览(TPS / MSPT / 内存 / CPU / 在线人数),用于部署后确认采集链路正常。

**关键配置项速览**(完整说明见 `plugin/src/main/resources/config.yml`,修改后需重启或重载生效)

| 配置键 | 默认值 | 作用 |
|---|---|---|
| `collect-period-ticks` | `100`(约 5 秒) | 指标采集周期 |
| `history-capacity` | `360` | 内存中近期历史保留份数 |
| `history-retention` | `30` | 启动画像归档保留份数 |
| `history-file.enabled` | `true` | 历史指标 JSONL 落盘开关 |
| `history-file.retention-days` | `7` | 历史文件保留天数 |
| `history-file.max-total-mb` | `200` | 单实例历史文件总体积上限(MB) |
| `deadlock.enabled` | `true`（仅 debug 生效） | prod 不做周期扫描。控制台可用 `/probe debug deadlocks` 立即检查一次 |
| `world.chunks-per-tick` | `64` | Bukkit/Paper 每 tick 所有世界合计检查的区块上限，取值 1 至 1024 |
| `world.sample-period-ticks` | `600`(约 30 秒) | 世界/实体采样周期 |
| `metrics.enabled` | `false` | Prometheus `/metrics` 端点开关(默认关闭、仅本机) |
| `network-forensics.enabled` | `false` | 逐包取证开关。默认关闭，用 `/probe forensics on` 临时开启排查 |
| `network-forensics.retention-days` | `7` | 取证记录保留天数 |
| `network-forensics.max-total-gib` | `1` | 取证库有效数据体积上限(GiB)；WAL 与删除产生的空闲页由 checkpoint/增量回收逐轮收敛 |

### 1.0.1 排查时才开的数据包取证

`network-forensics` 默认**关闭**。逐包明细属于事故现场临时取证用途，不是常开监控：500 玩家规模下
每秒约 1.5 万行、每天约 500 GB，11 分钟就能写满上限，且约 88% 是实体移动/转头这类高频状态广播。
常开只会持续打满磁盘（机械盘上尤其明显），而载荷默认不记录，复盘价值有限。

推荐用法——怀疑刷包、攻击或某个插件异常发包时：

```
/probe forensics on      # 控制台执行，立即开始逐包记录
（复现问题，等待若干分钟）
/probe forensics off     # 抓够就关，避免继续写盘
/probe forensics status  # 查看开关状态与丢弃计数
```

- **仅控制台/RCON 可执行**：开启后会把玩家 IP、UUID 与包类型落库，不接受游戏内玩家自行开启。
- 若开启时存量库需要迁移/整理，命令会提示“准备中”；整理完成后 `status` 才进入开启中，准备窗口不会假装已开始采集。
- 关掉之后逐包写入停止，但数据仍在库里；重启后即使仍默认关闭，也可用 Web 面板（需 `web.enabled=true` 且非托管模式）或只读 API 按时间范围查询。只读状态仍保留一个低频维护线程，只做过期清理与 checkpoint，不再接收新包。
- **流量聚合指标（PPS / 带宽 / 包类型 Top-N）是纯内存的，与此开关无关，始终可用**——日常看流量用它，不需要开取证。
| `alert.enabled` | `false` | 告警引擎开关(默认关闭) |
| `http-monitor.enabled` | `true` | 仅 debug 下允许的 HTTP/TCP 外呼监控（需挂载 agent） |
| `incision.enabled` | `false` | Bukkit/Paper `enablePlugin` 方法级精确归因；启用后需重启，失败自动降级 |
| `debug` | `false` | 运行模式，见[热重载指南](wiki/Configuration.md) |
| `server-name` | `""` | 实例名;留空自动生成稳定实例 ID |

### 1.1 可选:启用启动期 agent

ServerProbe 是**二合一 jar**——同一个 `ServerProbe.jar` 既是 `plugins/` 下的插件,又可作 `-javaagent`。**默认无需任何额外操作**,丢进 `plugins/` 即为功能完整的纯插件。

若要额外采集 ServerProbe **自身加载之前**的盲区(逐插件精确耗时、库下载耗时、主线程栈采样、对外 HTTP/TCP 外呼监控),在**启动命令**中加一行 `-javaagent` 指向同一个 jar:

```bash
java -javaagent:plugins/ServerProbe.jar -jar paper.jar
```

- **手动启用**:必须自行修改启动命令 / 启动脚本。**不加这行则纯插件模式照常工作**,所有既有能力不受影响。
- **为何安全**:这是**启动期命令行 premain**(由 JVM 在 `main` 之前加载),**不是运行时 self-attach**,在 Paper + JDK21/24 上零警告、不受 JEP 451 限制;premain 顶层 `catch(Throwable)` 兜底,启用失败一律静默降级,不会崩 JVM。
- **当前边界**:仅 **1.21.4 Paper 单端真机验证**;Folia 无单一主线程,主线程栈采样降级标 N/A;BungeeCord 端推迟。引入唯一新依赖 ASM(已 relocate 隔离)。

### 1.2 可选：启用 Incision 方法级归因

仅 Bukkit/Paper 端支持。将配置改为以下内容后重启服务端：

```yaml
incision:
  enabled: true
```

- 成功采集时，启动画像的 `incisionActive=true`，并含 `incisionPluginEnableTimings`。
- 未命中有效切点时仍按普通启动画像继续，记录为 `incisionActive=false`；无需移除 jar。
- Incision 生命周期在停服卸载 advice。恢复默认采集行为只需改回 `false` 后重启。
- 已在 Paper `1.21.11-132` + JDK `21.0.4` 真机验收；Spigot、Folia、BungeeCord 不在本功能验证范围内。

---

## 2. 升级

1. 用新版本 `ServerProbe-*.jar` 替换 `plugins/` 下的旧 jar。
2. 重启服务端。

- **配置兼容**:落盘根对象均含 `schemaVersion`(`StartupProfile` 当前 = 4，M1 = 1),用于格式演进与向后兼容;新版本读旧文件、旧版本读新文件均以 `schemaVersion` 容错。配置文件向后兼容,新增项使用默认值,无需手工迁移。
- **破坏性变更**:升级前查阅 `CHANGELOG.md`,确认本次升级是否包含破坏性变更(配置键改名、落盘格式 `schemaVersion` 跃迁等)再操作。

---

## 3. 数据备份与恢复

**备份对象**:插件数据目录(Bukkit / BungeeCord 为 `plugins/ServerProbe/`,Velocity 为 `plugins/serverprobe/`),包含:

- `config.yml` —— 配置文件。
- `data/startup/` —— 启动画像:`latest.json`(最近一次,供启动对比)+ `<epochMs>.json`(历次归档)。
- `data/metrics/<实例>/metrics-<yyyyMMdd>.jsonl` —— 历史指标,按实例分目录、按自然日滚动的 JSON Lines。
- `data/flamegraph/flamegraph-<时间戳>.html` —— 导出的启动火焰图自包含 HTML(挂载 agent 后由 `/probe flamegraph` 生成)。
- `data/http/http-<yyyyMMdd>.log` —— 对外 HTTP/TCP 外呼记录(挂载 agent 后落盘)。

**多实例**:落盘按实例分目录存放(`data/metrics/<实例>/`),备份时按实例分目录管理,避免互相覆盖。

**保留策略由配置控制**(到期文件由插件自动清理,无需人工干预):

- `history-retention` —— `data/startup/` 启动画像归档保留份数。
- `history-file.retention-days` —— 历史指标 JSONL 保留天数。
- `history-file.max-total-mb` —— 单实例历史文件总体积上限,超出从最旧文件起清理至达标,**绝不删除当天文件**。

**恢复**:纯文件存储、无数据库。停服后将备份的 `plugins/ServerProbe/`(或其中的 `config.yml` + `data/` 目录)还原到原位,再启动即可。

---

## 4. 回滚

1. 将 `plugins/` 下的 jar 换回上一个版本。
2. 重启服务端。

- 落盘文件向后兼容:旧版本读取新格式文件时以根对象的 `schemaVersion` 容错,通常无需清理 `data/`。
- 若回滚跨越了破坏性的 `schemaVersion` 跃迁,先查 `CHANGELOG.md` 评估影响;必要时将 `data/` 一并还原到对应版本的备份。
- **代码层面的回滚**(撤销某次提交 / 某个功能)走 SDD 流程,见 `sdd-rollback-change` 技能:优先 `git revert`,先评估兼容影响,再同步文档。

---

## 5. 排障

**① Prometheus 端口被占用**

- 现象:`metrics.enabled: true` 时端点起服失败。Windows 上可能报 `Address already in use` 但 `netstat` 查不到占用进程——这是撞上系统动态保留端口段。
- 行为:端点起服失败会**优雅降级**(打印 WARN 日志),**不影响插件其余功能与服务端启用**。
- 处理:换一个端口。Windows 可用 `netsh int ipv4 show excludedportrange protocol=tcp` 查看保留段,改 `metrics.port` 为范围外端口。Linux 生产环境无此问题。

**② 启动期 agent 未生效**

- 检查启动命令里 `-javaagent:plugins/ServerProbe.jar` 的路径是否正确(相对路径以启动工作目录为基准)。
- 查看启动日志确认 agent 是否加载。premain 启用失败会**静默降级**为纯插件模式,这属正常容错,不会崩 JVM。
- 未挂载 agent 时,`/probe flamegraph`、`/probe http` 及启动画像中的逐插件精确耗时 / 库下载耗时 / 主线程热点等增强项不可用,属预期。

**③ Incision 未激活或自动降级**

- 确认 `incision.enabled: true` 后已完整重启服务端；默认 `false` 时不记录精确耗时是预期行为。
- `incisionActive=false` 且精确耗时列表为空表示未命中有效切点，插件和服务端仍会继续启用。
- 若需停用采集，改回 `false` 并重启；停服时 Incision 自动卸载 advice。

**④ 日志位置与 debug 开关**

- 探针日志走服务端控制台 / 日志文件,级别 ERROR / WARN / INFO / DEBUG。
- 控制台可用 `/probe debug on` 临时开启诊断，完成后用 `/probe debug off`。修改文件后用 `/probe reload` 生效。

**⑤ Folia 下的预期降级(非故障)**

- TPS / MSPT 全局栏位取 `FOLIA_GLOBAL_REGION` 的 global region `TickData` 健康度；它只反映非区域化工作的 tick，不含各普通 region 的计算负载。原生最差 5%/1% 段均值映射为 p95/p99，属于近似分位语义而非逐 tick 精确分位。
- global region 桥接或采样链路失败时，全局字段按 null/N/A 降级并记录 WARN；不得用已观测 region 汇总回填全局栏位。
- 世界的区块数和实体数来自区域汇总。缺少汇总时显示 **N/A**。方块实体数恒为 **N/A**，不走普通 Bukkit 分批扫描。
- 启动期 agent 主线程栈采样标 **N/A**(无单一主线程)。

**关键日志 / 数据位置一览**

- 配置:`plugins/ServerProbe/config.yml`
- 启动画像:`plugins/ServerProbe/data/startup/`
- 历史指标:`plugins/ServerProbe/data/metrics/<实例>/`
- 火焰图:`plugins/ServerProbe/data/flamegraph/`
- 外呼记录:`plugins/ServerProbe/data/http/`

---

## 5.1 接 Grafana 看板与告警(FR-27)

仓库 `grafana/` 目录随发行提供**导入即用**的看板与告警规则模板;指标名 / label / 单位的唯一真源是 [API.md §5.4](API.md),模板只引用不发明——指标演进时模板同步维护。

**导入看板**

1. 确认探针侧已开启 `/metrics`(`metrics.enabled=true`,默认仅本机 + token 可选,见 §1 与 config 注释)。
2. Grafana → Dashboards → New → Import,选择仓库内 `grafana/dashboard.json`。
3. 选择你的 Prometheus 数据源(面板经 `datasource` 变量切换),`serverId` 变量可筛选实例。
4. 面板总览:TPS / MSPT p95 / 在线 / 堆占用率 → JVM(内存 / GC 速率 / 线程与死锁)→ TPS / MSPT / 世界与 ping 分布 → 运行期 CPU 归因(debug 开启或手动采样后有数据)→ 启动画像(FR-25,v0.6.0 起;代理端无此维度)→ 代理端与网络取证。

**导入告警规则(可选,对接 Alertmanager)**

1. 将 `grafana/alerts.yml` 放入 Prometheus 规则目录(`rule_files` 加载),重载 Prometheus。
2. 5 条规则与探针内置告警(FR-05)口径一致:TPS < 18(WARN)/ < 15(CRITICAL)、MSPT p95 > 50ms、堆 > 90%、死锁 ≥ 1(CRITICAL,立即)。只有周期检测提供有效样本时才能判断死锁。监控端应保留缺失状态，避免把未检测折算为零。
3. 阈值与 `for` 时长请按服调整:探针防抖为 `sustain-cycles × 采集周期`(默认 3 × 5s = 15s),模板取 2m 更稳。
4. 与探针内置告警**相互独立**:内置告警走日志 / 游戏内 / Webhook 三通道(见 config `alert` 段),本模板走 Prometheus → Alertmanager 链路;按需二选一或并用。

---

## 6. 构建与版本(运维相关)

**构建命令**(在项目根目录执行)

| 命令 | 用途 |
|---|---|
| `./gradlew build -Pversion=0.8.1` | 以显式版本构建发行产物；显式 `-Pversion` 优先，适合可重复构建与验证 |
| `./gradlew build` | 在 `master` 上构建 `0.0.0-dev.<short_sha>` 滚动开发版本；正式标签上下文则从 `vX.Y.Z` 派生正式版本 |
| `./gradlew taboolibBuildApi -PDeleteCode -Pversion=<版本>` | 构建**开发版本**(含 TabooLib 本体,供开发者使用,不可运行;`-PDeleteCode` 移除逻辑代码以减小体积) |
| `./gradlew test -Pversion=<版本>` | 以指定版本运行单元测试 |

版本来源遵循 [ADR-0034](adr/0034-tag-derived-version-and-master-snapshot.md)：显式 `-Pversion` 优先，其次为当前提交的正式 `vX.Y.Z` tag，再使用 `0.0.0-dev.<short_sha>` 派生滚动开发版本，不绑定下一正式版本；无法读取 Git 提交时使用 `0.0.0-dev.local` 兜底。根 `gradle.properties` 不再是可变版本真源；`v0.8.0` 及更早历史版本仍按原静态字段口径记录。

**正式发布操作**：先通过 PR 合入 `master`，确认该提交的 CI 通过。手动运行 [E2E](../.github/workflows/e2e.yml)，选择 `all` 并填入拟发布版本，检查完整 13 项均有 `status=PASS`，且工作流所验提交仍为主干目标。再在该提交上创建附注标签 `vX.Y.Z`。本流程已在 2026-12-21 发布 `v0.9.0`；正式 Release 核验了同一候选 jar、提交、版本和 SHA-256。

**开发快照**：每次推送到 `master` 都会更新 `snapshot` 轻量标签及同名预发布。只允许当前主干提交写入；标签被其他运行改动时停止覆盖。工作流在新包上传并核对摘要后才清理旧的自动命名快照包，不移动任何正式标签。

**发布演练**：手动运行 [Release](../.github/workflows/release.yml)，填 `version`，保持 `dry_run=true`，核对候选版本、变更说明和校验和。手动 [Snapshot](../.github/workflows/snapshot.yml) 仅演练。两者都不创建或修改 Release、标签或 PR；演练不能代替正式标签校验及完整真机验收。

## 7. 性能回归守门（FR-51）

性能优化以画像驱动，复跑守门用手动基准流程（机器噪声下固定阈值 CI 门禁会抖动误报，故不设自动阈值）：

1. 起一台 Paper 真服并启用取证（`network-forensics.enabled: true`，白名单含 `serverprobe:test` 频道）。
2. 负载发生：`cd e2e-bot && node src/floodLoad.js [bots] [payloadBytes] [intervalMs]`（默认 5 bot × 1KB/50ms；`FLOOD_HOST`/`FLOOD_PORT` 指向目标服）。
3. 画像：`jcmd <pid> JFR.start settings=profile duration=120s filename=<输出路径>`，对比维度：
   - 稳态 CPU：`jdk.ExecutionSample` 中插件归因样本占比（剔除重定位框架包名）；
   - 分配：`jdk.ObjectAllocationSample` 插件归因计数；
   - IO：`jdk.FileWrite` 慢写事件数（健康基线为零）；
   - 启动：boot 期 JFR 中插件业务逻辑帧（基线为零，成本在框架装配，不可控）。
4. 判定：同机同负载对比前后两轮，插件归因占比/分配不得显著上升；上升即退化，须画像定位后修复。同一维度至少 3 轮取趋势，单次异常值不作数。

**一键跑三轮（推荐）**：`e2e-bot/src/perfRerun.js` 把上面 1–4 步串成可复跑流程，条件指纹逐轮记录，产物一律落 `.tmp/`：

```bash
# 先确认前置条件（运行目录、Paper jar、mineflayer、jcmd/jfr），不起服
cd e2e-bot && npm run perf-rerun -- --dry-run
# 基线与候选各三轮（jar 换成实际路径；端口默认从运行目录读取）
npm run perf-rerun -- --baseline ../../plugin/build/libs/ServerProbe-0.8.0.jar \
  --candidate ../../plugin/build/libs/ServerProbe-0.9.0.jar --rounds 3 --output ../../.tmp/fr51
```

就绪判据使用本轮 JVM 在 `data/startup/latest.json` 写出的 `ACTIVE` 阶段。条件指纹中 `readySource` 为 `startup-profile-active`，耗时包含画像落盘延迟。请用同一版脚本复测基线和候选，避免与旧日志轮询结果混用。

每轮产物为 `<label>-r<N>.{jfr,server.log,flood.log,json}`，汇总在 `summary.md`（逐维度基线与候选各轮值、均值与结论）。有失败轮次时脚本以非零码退出并列出原因。
