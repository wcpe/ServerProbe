# 生产和调试模式

`plugins/ServerProbe/config.yml` 是本机配置入口。旧配置无需删除或重新生成。缺少 `debug` 或设为 `false` 时进入 **prod**。日常保留 JVM、TPS、MSPT、在线人数、流量聚合和已配置的历史、告警、管理桥。业务面板的进程 CPU 仍可用。

## 单次排查

只想知道哪些插件在用线程时，控制台执行 `/probe cpu sample`，稍后用 `/probe cpu` 查结果。前者提交一次后台抓栈，全服共用一秒冷却，同一时刻只执行一轮。后者及指标读取只查已有样本。prod 最多保留最近一次手动结果。空注册表不会抓取 JVM 线程，BungeeCord 和 Velocity 默认没有插件归因注册器。

连续排查时用 `/probe debug on`，完成后用 `/probe debug off`。通过 `/probe debug status` 查看当前模式、周期任务和间隔。命令切换不会写回文件。`/probe reload` 读盘并清除临时模式，重启或管理面重新下发、移除 `debug` 也会恢复配置控制。以上改变状态的命令仅限控制台或 RCON。

| 功能 | prod | debug |
|---|---|---|
| 运行期插件 CPU 归因 | 不自动抓栈 | `cpu.enabled` 默认允许。每线程最多 40 帧，间隔至少 20 ticks，窗口 1 至 3600 轮 |
| 周期死锁检测 | 关闭 | `deadlock.enabled` 默认允许，设为 `false` 并重载可单独关闭 |
| 调试日志 | 关闭 | 开启 |
| HTTP/TCP 外呼监控 | 关闭 | 受 `http-monitor.enabled` 控制，需已挂载启动 agent。请求头记录需单独授权 |
| 按实体类型统计 | 关闭 | 按 `world.entity-types` 采集。Folia 仍只读区域汇总 |
| Web、Prometheus、MCP、逐包取证、运维写权限 | 由各自开关控制 | 不随 debug 自动开启 |

`cpu.enabled: true` 是 debug 下的许可。旧文件保留该值也不会让 prod 周期抓栈。显式执行线程诊断、Arthas 命令或添加 `-javaagent` 启动参数仍会执行相应的人工诊断。进程 CPU 采集独立于死锁检测。

控制台可执行 `/probe debug deadlocks` 在后台检查一次，或通过已授权的 MCP 调用 `thread_deadlocks`。这些操作不改变调试模式。死锁检查可能触发 JVM 安全点，请按需使用。关闭周期检测时，快照中 -1 表示没有检测结果，Prometheus 省略该指标，已有告警不会据此判定恢复。

## 持久配置

以下示例在生产每 100 ticks 汇总指标，调试时改为 40 ticks。把这些键合入现有配置，避免覆盖凭据或其他设置。

```yaml
debug: false
cpu:
  enabled: true
  sample-period-ticks: 20
  window-rounds: 60
profiles:
  prod:
    collect-period-ticks: 100
  debug:
    collect-period-ticks: 40
    world:
      sample-period-ticks: 200
    cpu:
      sample-period-ticks: 40
```

优先级由高到低为托管有效值、当前模式的覆盖项、顶层公共项、代码默认值。模式覆盖只接受下表中的采集设置。端口、凭据、取证和写权限始终放在顶层对应段中。托管身份由本地身份文件决定，管理桥不会通过配置下发打开本机监听端口。

| `profiles.prod` 与 `profiles.debug` 可覆盖的设置 | 键名 |
|---|---|
| 周期与历史 | `collect-period-ticks`、`history-capacity`、`history-file.enabled`、`aggregation.window` |
| 世界与区域 | `world.sample-period-ticks`、`world.chunks-per-tick`、`world.entity-types`、`folia.observed-region-expire-seconds` |
| CPU 与死锁检测 | `cpu.enabled`、`cpu.sample-period-ticks`、`cpu.window-rounds`、`deadlock.enabled` |
| 监控外呼 | `http-monitor.enabled`、`http-monitor.drain-period-ticks`、`http-monitor.log-to-console`、`http-monitor.file-enabled` |

## 大型世界的采集预算

普通 Bukkit/Paper 的 `world.chunks-per-tick` 默认 64，允许 1 至 1024，支持 prod、debug 和托管覆盖。修改本机配置后用 `/probe reload` 生效。调小额度可以分散每拍工作，代价是新快照发布较晚。采集途中改变额度或实体类型开关会撤下未完成的轮次，保留完整缓存，下一轮按新配置采集。

所有世界共享同一额度。单次扫描还会检查约 1 ms 的软预算，已经进入的服务端调用无法中断。枚举已加载区块、获取实体列表或读取单个复杂区块仍可能超过预算。采集没有完成时，下一次周期触发会直接跳过。Folia 继续读取区域汇总，不使用此额度。额度只限制周期采集。桥接与运维状态的按需查询仍会实时枚举区块，应避免高频轮询。

## 热重载边界

修改文件后执行 `/probe reload`。命令在后台解析候选配置，配置错误或组件重配失败时报告失败并尝试恢复旧配置。托管配置通过现有 `config_push` 校验和自检后执行同一组组件更新。重复加载相同的采样周期不会累加任务。

| 设置 | 生效时间 |
|---|---|
| debug、CPU、世界、代理探活、流量采集、HTTP 监控、告警开关和规则 | 重载后调整任务或下一轮按新设置读取 |
| 历史容量、过期、清理、推送间隔和自检周期 | 下一次写入、读取或定时循环。修改容量保留最近记录 |
| 网络取证、载荷白名单和长度 | 重载后使用新策略，取证启停只在配置开关变化时覆盖临时选择 |
| metrics、web、MCP 的开关和监听设置 | 后台启停或重新绑定。修改端口或鉴权会中断现有连接，仍遵守托管模式监听限制 |
| 桥接线路 | 修改本地 `bridge` 段会排空并重建线路。托管连接仍以身份文件为准，模式切换不重建线路 |
| 运维写权限 | 后续操作按本机授权检查。禁止由模式覆盖或托管推送提升权限 |
| 启动画像、Incision、JVM 启动参数 | 只影响下次启动，无法追溯已结束的启动过程 |
| 身份文件、Arthas 任务池和工件保留参数 | 身份文件在启动时判定。任务池参数在重新启动 Arthas 时读取，已在途任务沿用原限额 |

开启 debug 可能增加 JVM 安全点和日志写入。长时间运行时建议使用 prod。对生产环境做短时验证时，可观察 JVM 安全点日志中 `ThreadDump` 的变化，同时排除其他诊断工具主动触发的抓栈。
