# ServerProbe

面向 Minecraft 服务器的轻量级运维探针。使用同一个 jar 为 Bukkit、Spigot、Paper、Folia、BungeeCord 与 Velocity 3.1.1–4.x 提供启动分析、运行指标、网络取证、代理健康与 Prometheus 输出。

[![版本](https://img.shields.io/github/v/release/wcpe/ServerProbe?label=version&sort=semver)](https://github.com/wcpe/ServerProbe/releases)
[![构建](https://img.shields.io/github/actions/workflow/status/wcpe/ServerProbe/ci.yml?branch=master&label=build)](https://github.com/wcpe/ServerProbe/actions)
[![许可证](https://img.shields.io/badge/license-MIT-blue)](LICENSE)
[![Java](https://img.shields.io/badge/Java-8%2B-red)](#兼容性与验收)

[下载最新正式版](https://github.com/wcpe/ServerProbe/releases/latest) · [查看更新日志](CHANGELOG.md)

项目坚持只读采集与默认安全。可选增强默认关闭，失败时降级，不应影响服务器或其他插件启动。

## 能做什么

- **定位启动慢**：记录启动总时长、生命周期、世界加载和插件启用耗时，并可与上次启动画像对比。
- **采集运行指标**：JVM、GC、线程、CPU、TPS、MSPT、在线人数与世界负载统一采集、聚合和落盘。
- **正确观测 Folia**：全局栏位使用 `FOLIA_GLOBAL_REGION` 的 global region `TickData` 健康度（不含各 region 的计算负载），并对含玩家的真实 region 输出独立明细、世界汇总与过期状态；Folia 的 p95/p99 为原生最差段均值的近似语义。
- **网络取证**：Bukkit 系、BungeeCord 与 Velocity 全平台采集双向流量与包速率；本地 SQLite 保存重要包证据，Prometheus 只输出脱敏聚合，完整 IP/载荷仅经鉴权的 Web 面板与只读 API 可查。
- **观测代理网络**：BungeeCord 与 Velocity 提供子服在线、RTT、可达性、玩家路由和玩家 ping。
- **业务插件自助接入**：探针只做业务面板与业务插件之间的路由中介，不内置任何业务域实现；第三方插件经 `api` 的 `ServerProbeAPI.businessHost()` 自行注册命令与事件。
- **事故诊断控制面（可选，默认关闭）**：手动开启后外部 MCP 客户端经 JSON-RPC 读取状态、执行服务器命令、查看线程/死锁，并驱动内嵌 Arthas Core（Java 8–16 用 3.1.1，Java 17+ 用 4.3.2）进行 watch/trace/类重定义等深度诊断；v0.5.0 起支持运行期开关——线上出问题时控制台 `/probe mcp on` / `arthas on`，处理完 `off`，不写回配置。
- **多种查看方式**：游戏内 `/probe`、Prometheus `/metrics`、本地 JSON/JSONL、内置 Web 面板与告警。
- **按需精确归因**：支持启动期 `-javaagent` 与 Bukkit/Paper 的 Incision 方法级归因；两者均为可选能力。

## 快速开始

1. 从[最新正式版](https://github.com/wcpe/ServerProbe/releases/latest)下载 `ServerProbe-v<版本>-embedded.jar` 或 `ServerProbe-v<版本>-shared.jar`，可用同页的 `SHA256SUMS.txt` 校验文件。
2. 将 jar 放入服务端的 `plugins/` 目录（Velocity/BungeeCord 同样放入其插件目录）。
3. 重启服务器。首次启动会生成 `plugins/ServerProbe/config.yml`。
4. 在游戏内执行 `/probe health`，或按需启用 Prometheus 后访问 `/metrics`。

从源码构建时执行 `./gradlew build verifyBytecodeGate`。两个包均在 `plugin/build/libs/`，只安装一个。已有 [TabooLibProvider 6.5.1](https://github.com/wcpe/taboolib/releases/tag/v6.5.1) 时选择 shared，其余环境选择 embedded。两者都保留 Java Agent 清单，使用 `-javaagent` 时同步调整路径。升级前先备份原 Jar 和数据目录，完整停服后再替换。

Latest 在合并到默认分支后更新。Snapshot 仅从 master 手动指定 `X.Y.Z-SNAPSHOT`，默认只做演练。正式版沿用稳定标签发布及完整真服验收，验收运行独立包。两个包均检查平台描述符、IoC、诊断依赖、归档校验和与字节码。

同一个 jar 可直接用于 Bukkit/Spigot/Paper/Folia、BungeeCord 或 Velocity 3.1.1–4.x。代理端只采集网络与子服健康，不采集世界、TPS 或 MSPT。

## 运行模式

默认 `debug: false` 使用 prod，不做周期性 CPU 抓栈和死锁扫描。控制台执行 `/probe cpu sample` 采一次线程栈，执行 `/probe debug deadlocks` 单次检查死锁，或用 `/probe debug on` 临时连续采集，完成后执行 `/probe debug off`。修改本机 `config.yml` 后用 `/probe reload` 热重载。详见[模式覆盖与重载范围](docs/wiki/Configuration.md)。

## 常用命令

| 命令 | 用途 |
|---|---|
| `/probe health` | 查看健康概览 |
| `/probe startup` | 查看启动画像与历史对比 |
| `/probe tps`、`/probe gc`、`/probe world` | 查看 TPS、GC 与世界指标；Folia 的 `/probe tps` 使用 `FOLIA_GLOBAL_REGION` 全局健康度并另含已观测 region 明细 |
| `/probe ping`、`/probe proxy`、`/probe cpu` | 查看网络、代理与 CPU 归因 |
| `/probe flamegraph`、`/probe http` | 查看启动火焰图与近期外呼（需启动 agent） |
| `/probe mcp <on\|off\|status>`、`/probe mcp arthas <on\|off>` | 运行期起停 MCP 控制面与内嵌 Arthas（仅控制台/RCON；只作用于当前运行期，不写回配置） |

根权限为 `serverprobe.command`；子命令权限为 `serverprobe.command.<子命令>`。

## 可选增强

### 启动期 agent

以启动参数启用额外的启动期精确采集：

```bash
java -javaagent:plugins/ServerProbe.jar -jar paper.jar
```

不添加该参数时，普通插件功能不受影响。

### Incision 方法级归因

仅 Bukkit/Paper 支持，默认关闭。启用后重启服务端：

```yaml
incision:
  enabled: true
```

它会记录 `SimplePluginManager#enablePlugin` 的逐插件精确耗时。未命中有效切点时，ServerProbe 自动保留普通启动画像并继续运行。

### MCP 诊断控制面（默认关闭）

`mcp.enabled=true` 时开放 MCP Streamable HTTP（JSON-RPC 2.0）端点，供外部 MCP 客户端读取状态、执行服务器命令并调用内嵌 Arthas Core；v0.5.0 起亦可在运行期用 `/probe mcp` 开关（见 [ADR-0028](docs/adr/0028-mcp-runtime-toggle.md)）。安全边界：

- 默认监听 `127.0.0.1:9942` 且不启用；不提供 TLS，也不强制密钥——但**开启该控制面即等于授予 JVM 完整控制权限**（类重定义、任意 JVM 内代码求值），请仅在明确授权的事故场景开启。
- 监听非回环地址或使用空密钥时会打印醒目中文 WARN，审计不记录密钥与命令正文。
- 不提供 OS Shell；Arthas 上游 Telnet/HTTP/MCP 端口不监听。

## 兼容性与验收

以下为 **v0.5.0 已验收版本**的验收记录（验收矩阵随版本滚动更新，历史版本口径见 wiki 与 CHANGELOG）。

| 环境 | 已验证范围 |
|---|---|
| Paper 1.20.1 + JDK 21 | 指标、命令、Prometheus、Web 面板、FR-08/FR-09/FR-10 自动化 E2E、网络取证、MCP 诊断 |
| Paper 1.21.11 + JDK 21 | Incision 采集、降级与性能 |
| Paper 26.2 + JDK 25 | 加载、只读 API 门面快照与启动画像（MC 新版本号方案） |
| Spigot 1.8.8 + Java 8 | 加载、JVM、TPS/MSPT、玩家与世界指标 |
| Spigot 1.20.1 | 网络取证、MCP 诊断（Arthas 3.1.1 路径见 Java 8 验收） |
| Folia 1.21.4 + JDK 21 | 加载、JVM/玩家/世界指标；`FOLIA_GLOBAL_REGION` 全局 tick 健康度（不含各 region 的计算负载）；已观测 region 明细（详见 [`docs/specs/folia-observed-regions.md`](docs/specs/folia-observed-regions.md)）、网络取证与 MCP 诊断 |
| BungeeCord 1.19-R0.1 #1700 + Java 8 | 加载、`/probe proxy` 与 Prometheus；另经验收网络取证与 MCP 诊断 |
| BungeeCord #2088 + 两个 Paper 后端 | 在线数、RTT/可达性、切服路由与玩家 ping |
| Velocity 3.1.1 / 3.5.1 / 4.1.0（JDK25） | 加载、指标、后端 RTT/可达性、切服路由、玩家 ping、网络取证（详见 [`docs/specs/velocity-platform.md`](docs/specs/velocity-platform.md)）；MCP 诊断 |

多版本矩阵共 **11 个场景**（Paper 1.8.8 / 1.12.2 / 1.16.5 / 1.17.1 / 1.18.2 / 1.19.4 / 1.20.4 / 1.21.1 / 26.2，Spigot 1.8.8 / 1.16.5）于 2026-09-20 全量复跑**全部 PASS**（各场景起服 JVM：1.8.8–1.16.5 用 Java 8、1.17.1–1.19.4 用 Java 17、1.20.4 与 1.21.1 用 Java 21、26.2 用 Java 25）；FR-24 MCP 运行期两级开关于 Paper 1.20.1 完成全程不重启真机验收（端点/Arthas 二次加载、幂等与线程清理）。完整验收与能力边界见 [PRD](docs/PRD.md) 和 [更新日志](CHANGELOG.md)。

开发时可额外运行 [E2E 验收](e2e/README.md)：

```powershell
.\gradlew.bat e2eReadApi
.\gradlew.bat e2eStorageSpi
.\gradlew.bat e2eBridgeFixture
.\gradlew.bat e2eChunkFixture
.\gradlew.bat e2eTopicFixture
.\gradlew.bat e2eHealthFixture
.\gradlew.bat e2eReloadFixture
.\gradlew.bat e2eNetworkForensicsPaperWithBot
.\gradlew.bat e2eFoliaObservedRegionsWithBot
.\gradlew.bat e2eMcpDiagnosticsPaper
```

## 文档

- [安装与配置 Wiki](docs/wiki/Home.md)
- [指标说明](docs/wiki/Metrics.md)
- [启动剖析说明](docs/wiki/Startup-Profiling.md)
- [架构](docs/ARCHITECTURE.md)
- [开放 API](docs/API.md)
- [运维手册](docs/OPERATIONS.md)
- [安全政策](SECURITY.md)

## 参与贡献

请先阅读 [贡献与维护指南](docs/CONTRIBUTING.md)。提交前运行：

```powershell
.\gradlew.bat build
```

## 许可证

[MIT License](LICENSE)
