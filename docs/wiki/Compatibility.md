# 版本与平台兼容

ServerProbe 的核心设计目标（G3）：**单 jar 覆盖 Bukkit 系 1.8–1.21.11 全版本（含 Folia）+ BungeeCord + Velocity 3.1.1–4.x**，核心 Java 8 字节码通用，版本/平台差异以**最小胶水**隔离。

## 一、全版本支持（MC 1.8 – 1.21.11）

| 维度 | 范围 | 说明 |
|---|---|---|
| MC 版本 | **1.8 – 1.21.11**（及 26.1） | 与 TabooLib `MinecraftVersion.supportedVersion` 一致 |
| 服务端类型 | CraftBukkit / Spigot / Paper / **Folia** / 其他 Bukkit 衍生 | Folia 识别为 Bukkit 变体，非独立平台 |
| 代理端 | **BungeeCord + Velocity 3.1.1–4.x** | 两端独立采集与展示，不做跨服务器聚合 |
| 运行 JRE | Java 8+ | 随服务端版本要求；核心 Java 8 字节码 |
| 编译 | 核心 Java 8 target | 仅直接继承高版本 NMS 类的个别胶水模块抬 toolchain |

## 二、多版本兼容机制

- **版本判断**：`MinecraftVersion`（`major`/`minor`/`isUniversal`/`isHigherOrEqual`）
- **NMS 抽象**：`nmsProxy<T>()` 运行期 ASM 重映射；优先反射访问，避免直接 `extends` 高版本类型
- **原则**：先通用，跑不通再拆胶水；绝大多数指标走 Bukkit API + JMX 全版本通用

## 三、平台差异处理

| 能力 | Bukkit 系 | Folia | 代理端 |
|---|---|---|---|
| TPS | Paper API / NMS 反射 / 自采样 | global region 健康度（`FOLIA_GLOBAL_REGION`，原生 TickData，不含各 region 计算负载）+ 已观测 region 明细 | 无此概念 |
| MSPT | Paper / 自研直方图兜底 | global region `TickData` 健康度 + 已观测 region 明细；p95/p99 为最差 5%/1% 段均值的近似分位 | 无此概念 |
| 调度 | TabooLib `submit` | TabooLib `submit`（原生适配） | 各自调度 |
| 世界/实体 | Bukkit API | `callRegion{}` 逐区域 | 不采集 |
| 网络取证 | ✅ | ✅ | ✅ |
| MCP 诊断 | ✅ | ✅ | ✅ |

## 四、真机验收矩阵（v0.5.0）

| 环境 | 已验证范围 |
|---|---|
| Paper 1.20.1 + JDK 21 | 指标、命令、Prometheus、Web、开放接口/集成/取证/诊断 E2E |
| Paper 1.21.11 + JDK 21 | Incision 采集、降级与性能 |
| Paper 26.2 + JDK 25 | 加载、只读 API 门面快照与启动画像（MC 新版本号方案） |
| Spigot 1.8.8 + Java 8 | 加载、JVM、TPS/MSPT、玩家与世界指标 |
| Spigot 1.20.1 | 网络取证、MCP 诊断 |
| Folia 1.21.4 + JDK 21 | 加载、指标、已观测 region 明细、网络取证、MCP 诊断 |
| BungeeCord #2088 + 两个 Paper 后端 | 在线数、RTT/可达性、切服路由、玩家 ping |
| BungeeCord 1.19-R0.1 #1700 + Java 8 | 加载、`/probe proxy`、Prometheus |
| Velocity 3.1.1 / 3.5.1 / 4.1.0（JDK25） | 加载、指标、后端 RTT/可达性、切服路由、玩家 ping、网络取证、MCP 诊断 |

多版本矩阵共 **11 个场景**（Paper 1.8.8 / 1.12.2 / 1.16.5 / 1.17.1 / 1.18.2 / 1.19.4 / 1.20.4 / 1.21.1 / 26.2，Spigot 1.8.8 / 1.16.5）于 2026-09-20 全量复跑**全部 PASS**，结果文件见 `build/mc-testkit/results/`。各场景起服 JVM：1.8.8–1.16.5 用 Java 8、1.17.1–1.19.4 用 Java 17、1.20.4 与 1.21.1 用 Java 21、26.2 用 Java 25（1.16.5 两处由 mc-testkit 的 `backend { javaVersion }` 强制锁定 Java 8）。
