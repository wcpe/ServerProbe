# ServerProbe 架构文档

> 本文是 ServerProbe 的技术架构说明,与[产品需求文档(PRD)](PRD.md)配套。PRD 回答 *What/Why*,本文回答 *How*。

## 1. 概述

ServerProbe 是一个 **Minecraft 服务器运维探针**,核心能力为"开服慢剖析"与"运维指标采集分析",目标覆盖 **Bukkit 系 1.8–1.21.11 全版本(含 Folia) + BungeeCord + Velocity 3.1.1–4.x**,单 jar 多端运行。

### 设计原则
1. **先通用,跑不通再拆胶水**:绝大多数指标走 Bukkit API + JMX(全版本+全平台通用),只有当通用 API 不支持某版本/平台功能时,才编写最小胶水。严禁一上来就建一堆空胶水模块。
2. **只读优先,绝不成为事故源**:主体只读采集,不改运行时;字节码插桩等危险手段默认关闭、失败静默降级。
3. **面向接口 + 运行时装配**:通用层定义接口,平台/版本实现运行时探测后装配,核心编译期不依赖任何具体实现。
4. **核心 Java 8 字节码**:保证产物可被 1.8–1.21.x 所有 JRE 加载;仅极少数必须直接引用高版本类型的胶水才抬 toolchain。

---

## 2. 总体分层

```
                       ┌─────────────────────────────┐
                       │           plugin             │  壳 + env install + 单 jar 打包
                       └──────────────┬──────────────┘
            ┌─────────────────────────┼─────────────────────────┐
   ┌────────┴────────┐      ┌─────────┴─────────┐      ┌─────────┴─────────┐
   │platform-bukkit/ │      │ platform-bungee/  │      │ integration-* /   │
   │platform-velocity│      │    nms-vXXX        │      │diagnostics-arthas │
   └────────┬────────┘      └─────────┬─────────┘      └─────────┬─────────┘
            └─────────────────────────┼─────────────────────────┘
                              ┌────────┴────────┐
                              │      core       │  通用采集编排/JMX/聚合/告警/呈现/本地存储+开放接口
                              └────────┬────────┘
                              ┌────────┴────────┐
                              │       api       │  契约:采集器接口 + 指标/启动画像模型
                              └─────────────────┘
```

依赖方向**单向向下**:`plugin → platform-* / nms-* → core → api`。`core` 与 `api` **不依赖任何平台 API**;`platform-*` 实现 `api` 的接口;`core` 通过运行时装配拿到实现。

---

## 3. 模块结构

| 模块 | 职责 | JDK/target | 平台 | env install | compileOnly 依赖 |
|---|---|---|---|---|---|
| **api** | 契约层(**纯 Java + Lombok 不可变模型**,ADR-13):指标模型、采集器接口 `*Collector`、只读 API/存储 SPI、公共枚举。零平台 API、**零 Kotlin metadata**,任意 Kotlin(含 1.x)/Java 版本可编译依赖。 | Java 8 | 通用 | `Basic` | `lombok`(仅编译期) |
| **core**(现 `project:core`) | 通用核心:采集编排/调度、JMX 采集(`java.lang.management.*`)、聚合/滑窗/分位、阈值告警、呈现格式化、**本地文件存储 + 开放接口**；FR-11 的 SQLite 取证由专用接口承载。 | Java 8 | 通用 | `Basic`+`I18n` | `project(":api")` |
| **platform-bukkit** | Bukkit/Paper/**Folia** 采集:在线人数、世界/区块/实体计数、TPS/MSPT、插件列表；可选 Incision `@Surgeon` `enablePlugin` 采集入口。Folia 分流(`Folia.isFolia` + `callRegion{}`)写在此。 | Java 8 | Bukkit(含 Folia) | `Basic`+`Bukkit`+`BukkitUtil`+`I18n`+`Incision` | `project(":api")` + `ink.ptms.core:*:universal` |
| **platform-bukkit-folia** | Folia 专属实现：区域枚举、TickData 读取与 global region 全局 tick 采样。编译期只绑定 `threadedregions` 补丁类型（跨映射同名），`net/minecraft` 接触点经运行时映射无关桥接（`FoliaRegionBridge`）解析,零桩、零映射绑定;只在 `Folia.isFolia` 时经 `Class.forName` 装配。 | **Java 17**(直调 record 类型) | 仅 Folia | — | `project(":api")` + `cn.allinmc:folia-server` + `cn.allinmc:folia-api` |
| **platform-bungee** | 代理端采集:子服在线/总人数、子服 ping/路由、`ProxyServer` 指标。标 `@PlatformSide(Platform.BUNGEE)`。 | Java 8 | BungeeCord | `Basic`+`BungeeCord` | `project(":api")` + `net.md-5:bungeecord-chat` |
| **platform-velocity** | Velocity 3.x/4.x 代理采集:总人数、子服 ping/路由、JVM 与 FR-11 管线；共同 API 源码分别经 3.1.1 / 4.1.0 编译门验证。 | Java 8 入口；4.x 兼容编译用 Java 25 | Velocity | `Basic`+`Velocity` | `project(":api")` + Velocity API(compileOnly) |
| **integration-multicurrencyeconomy** | MultiCurrencyEconomy 可选 Provider 与事件适配；独立发现、注册、卸载与事故边界。 | Java 8 | Bukkit | `Basic`+`Bukkit` | `project(":core")` + MCE API(compileOnly) |
| **integration-allininventorysync** | AllinInventorySync 可选 Provider 与事件适配；独立发现、注册、卸载与事故边界。 | Java 8 | Bukkit | `Basic`+`Bukkit` | `project(":core")` + AIS API(compileOnly) |
| **diagnostics-arthas** | MCP 控制面、原生诊断、Arthas 生命周期、任务、产物与审计。 | Java 8 | 通用 | `Basic` | `project(":core")` |
| **nms-vXXX**(可选,**按需才建**) | 仅当某指标必须**直接继承/引用** NMS 专有类型(无法反射绕过)时才建,如低版本读 `MinecraftServer.recentTps`。沿用 `nmsProxy {name}Impl$versionId` 多 Impl 范式。 | Java 8(全反射)/ 高 toolchain(直接 extends 高版本类) | Bukkit | — | `project(":api")`+`project(":platform-bukkit")` + 对应版本服务端 |
| **plugin** | 壳 + 打包:TabooLib 描述、IOC 自动接管、合并各模块产物进单 jar。 | Java 8 | 多端 | 全量 | `taboo(project(...))` |

> 演进:新增平台、集成和诊断模块均由 `plugin` 合入同一发行 jar；外部 API 与 SQLite 驱动不进入 jar。

---

## 4. 多版本兼容机制(MC 1.8 – 1.21.11)

依赖 TabooLib 的版本抽象,核心三件套:

### 4.1 版本探测:`MinecraftVersion`
- 取版本:`runningVersion`("1.21.4")、`major`/`minor`(supportedVersion 索引)、`versionId`(数字,如 `12101`)。
- 特征位:`isUniversal`(≥1.17,走 Mojang/universal 映射)、`isUnobfuscated`(≥26.1,不混淆)、`isUniversalCraftBukkit`(Paper 1.20.6+)。
- 比较:`isHigherOrEqual(V1_13)`/`isIn(min,max)` 等。

### 4.2 NMS 多版本抽象:`nmsProxy`
写一套 **Mojang 映射的抽象类 + Impl**,`nmsProxy<T>()` 在运行期用 ASM 把 Impl 字节码重映射到当前服务端的实际混淆名再实例化(结果缓存)。业务代码只见抽象类,版本差异收敛到 Impl 内部。

### 4.3 版本特定代码三手法
1. **运行期版本分支**(最常用):`if (MinecraftVersion.isUniversal) {...} else {...}`。
2. **`nmsProxy` + abstract/Impl**:封装跨版本 NMS 字段/方法差异;可配合 `bind="{name}Impl$versionId"` 按版本加载不同 Impl(`""`/`"17"`/`"26"`)。
3. **`@PlatformSide`**:平台级(Bukkit/Bungee)门控,非 MC 版本级。

### 4.4 ServerProbe 的版本策略
- **JVM/在线数/世界列表**:纯通用,零版本处理。
- **TPS/MSPT**:唯一需版本分支的关键点(见 §7.3)。
- **NMS 深度采集**:能反射就反射(`nmsClass`/`getProperty`),避免被高版本类型"传染"toolchain。

---

## 5. 多平台架构(Bukkit + BungeeCord + Velocity)

- **接口在 common,实现按平台隔离**:`api` 定义采集器接口;Bukkit/BungeeCord/Velocity 各自实现，运行时只激活当前平台对应实现；`core` 不直接引用任一平台 API。
- **生命周期**:`@Awake(LifeCycle.X)` —— CONST→INIT→LOAD→ENABLE→**ACTIVE(服务器完全启动)**→DISABLE。Bukkit/Bungee 一致。
- **单 jar 多端**:同一 jar 内写入 Bukkit、BungeeCord、Velocity 所需描述与入口，各端只触碰当前平台类。
- **代理端能力边界**:`ProxyPlayer` 多数字段在代理端 `Unsupported`(无世界/坐标);代理端只采网络拓扑类数据(总在线、各子服在线+ping、玩家路由、JVM)。

---

## 6. JDK / Toolchain 策略

**核心结论:除 Folia 专属实现外全部 Java 8 编译即可;Folia 实现单独隔离为 Java 17。**

| 场景 | 是否需抬 toolchain | 原因 |
|---|---|---|
| 核心逻辑、JMX 采集 | ❌ Java 8 | 纯 JDK API |
| Bukkit API 采集(全版本) | ❌ Java 8 | Bukkit API 向后兼容 |
| Folia 调度/采集(主模块侧) | ❌ Java 8 | 平台门 + `Class.forName` 按名装配,类型引用不进入 Java 8 产物 |
| Folia 服务端内部类型直调(`platform-bukkit-folia`) | ✅ Java 17(独立模块) | `TickData` 等嵌套类型是 record,Java 8 编译器无法引用其父类;Folia 本身要求 Java 17+,高版本字节码不构成兼容风险 |
| `compileOnly` 高版本服务端但**走反射** | ❌ Java 8 | javac 不加载未被直接引用的 class |
| **直接 `extends`/typed-reference 高版本 NMS 类** | ✅ 高 toolchain(独立模块) | javac 编译子类必须加载验证父类 class,JDK8 读不了 major≥53 |

要点:
- `compileOnly` 一个高字节码依赖**本身不强制**抬 toolchain(TabooLib `bukkit-nms-stable` 即 `compileOnly` 26.1 服务端却仍 Java 8,全程反射)。
- 真正"传染"的是**直接出现在源码符号里**的高版本类型(继承、字段类型、方法签名)。
- 因此 ServerProbe **优先反射**,把"必须直接引用高版本类型"的代码隔离到独立 `nms-vXXX` 模块单独抬 toolchain,绝不与 Java 8 核心混编。
- 跨 toolchain 依赖方向:高版本模块可 `compileOnly` Java 8 模块(安全);Java 8 核心**绝不**反向依赖高版本模块产物,只通过接口 + 运行时反射装配。

---

## 7. Folia 适配

### 7.1 识别
`Folia.isFolia` = `Class.forName("io.papermc.paper.threadedregions.RegionizedServer")` 成功与否。Folia 是 `Platform.BUKKIT` 的运行期变体,非独立平台。

### 7.2 调度(零胶水)
TabooLib `submit()/submitAsync()` 已适配:Folia 上自动走 `GlobalRegionScheduler`(同步)/`AsyncScheduler`(异步),**不碰已被移除的 `Bukkit.getScheduler()`**。
**规则:探针所有定时采集一律走 TabooLib `submit`,严禁直接 `Bukkit.getScheduler()`。**

### 7.3 TPS/MSPT(唯一需自研的关键点)
TabooLib **完全不封装** TPS/MSPT。ServerProbe 抽象 `ServerTickSampler` 接口,多实现:

| 环境 | TPS 实现 | MSPT 实现 |
|---|---|---|
| Paper(支持 `getTPS()`) | `Bukkit.getTPS()` | `Bukkit.getAverageTickTime()` + 每 tick `nanoTime` 直方图算分位 |
| 老版本/纯 CraftBukkit(无 `getTPS()`) | `nmsProxy` 读 `MinecraftServer.recentTps[]`,或自建 tick 任务采样 | 自建 tick 采样 |
| **Folia** | **global region tick 健康度**：`RegionizedServer.getGlobalTickData()` 的原生 `TickData`（1m/5m/15m 窗口，官方 `/tps` 同口径，source=`FOLIA_GLOBAL_REGION`），只反映非区域化工作、**不含各 region 的计算负载**；另有 per-region 明细；装配失败时降级 N/A | 同一原生 `TickData` 的 `timePerTickData` 全部/最差 5%/最差 1% 段均值，字段 p95/p99 为近似分位而非逐 tick 精确分位 |

### 7.4 已观测 region 指标(FR-12)

`FoliaObservedRegionService` 经 `ThreadedRegionizer.computeForAllRegions` 枚举全部 region，在读锁内记录区域标识、`RegionStats` 计数（实体/玩家/区块）和调度句柄。释放枚举锁后才调用采集回调，并且只为有玩家的 region 读取中心坐标和 1m `TickData` 报告。`getCenterChunk()` 内部会通过 `getOwnedChunks()` 获取同一把读锁，移出枚举回调可以避免嵌套获取 `StampedLock`，也让区块排序在枚举锁外完成。

实现位于独立子模块 `platform-bukkit-folia`（Java 17 编译，compileOnly `cn.allinmc:folia-server`/`folia-api`）。枚举、TickData、RegionStats 访问走编译期直编的 `threadedregions` 补丁类型（跨映射同名），唯一必须穿过 `net.minecraft` 的「世界句柄与中心区块坐标」由 `FoliaRegionBridge` 在运行时按实际成员解析——同一份字节码兼容 Mojang/Spigot 等任意映射，不再按映射系拆变体。运行时按 `Folia.isFolia` 经 `Class.forName` 装配——按名加载只是平台隔离手段，加载后接口内调用走普通虚方法分派。

实时世界计数与历史曲线分开保存。每轮采样一起发布所有世界的玩家、区块和实体数，每次状态查询只读取一轮。普通采样失败立即撤下旧计数并在下一轮重试，链接错误会停止采样。从采样开始算满三个采样周期（3 秒）仍未更新时，计数同样失效。Folia 的 `query_state` 保留世界元数据，缺测计数返回 `null`，实测为零时返回 `0`。

`FoliaRegionTickBuffer` 只用有玩家的 region 刷新明细。首次观测或中心区块变化时分配递增的 `regionSequence`；仍在枚举中但不再有玩家的 region 距最后观测超过 `folia.observed-region-expire-seconds`（默认 60 秒）后自然过期。合并、拆分或卸载后不再枚举到的 id 则由 `retainAlive` 直接移除，与旧窗口一律自然过期的原设计有别。`ObservedRegionMetrics` 提供世界、原始 id、序号、坐标、玩家、实体、区块和样本计数及 TPS/MSPT avg/p95/p99；p95/p99 为按 `SegmentData.count()` 归位的最差 5%/1% 段均值，非精确分位。`ObservedRegionWorldMetrics` 仅汇总当前已观测 region，不回填全局值。

同一快照由 `/probe tps`、Prometheus、Web 总览和 FR-08 `ServerProbeApi.read()` 读取；全局 TPS/MSPT 使用 `FOLIA_GLOBAL_REGION` 的 global region tick 健康度（不含各 region 的计算负载），逐 region 明细独立成段，region 序列指标绝不回填全局行。映射相关的世界句柄、regionizer 和中心区块坐标由 `FoliaRegionBridge` 运行时解析，详见 [ADR-0033](adr/0033-folia-global-region-and-mapping-agnostic-bridge.md)；实现与真实验收证据见 [FR-12 规格](specs/folia-observed-regions.md) 和 [ADR-23](adr/0023-folia-current-region-identity.md)。

### 7.5 实体/区块采集
- 非 Folia 在主线程按采样周期分批读取。每个世界只取得一份已加载区块列表，读取时跳过已经卸载的区块。支持过滤重载的 Paper 在筛选时计数，避免为每个方块实体创建状态快照。不支持过滤或忽略过滤器时，回退到逐区块读取。
- 所有世界共享每 tick 的区块额度和约 1 ms 的软预算。世界列表变更或同名世界重建时重新开始。跨 tick 只保留进行中的一个世界的区块数组和已完成的纯数据。读者取得上一份完整缓存，新的整轮结果一次发布。空闲时不运行续采任务。重复的周期触发不启动第二轮，失败和取消不提交部分结果。
- 按需查询继续实时读取。普通 Bukkit 的桥状态和运维状态复用同一份区块列表与轻量方块实体计数。单块读取失败时，桥接汇总跳过该块，运维总览保留不可用标记。深度状态仍从前 120 个区块取样统计类型，Paper 通过方块过滤接口读取类型，遇到不支持的实现则回退到状态快照。
- Bukkit 网络取证在玩家所属线程定位连接、复制身份，由连接自己的 Netty 事件循环安装和拆除处理器。安装完成前的包不补录。离线和停用先撤销待安装任务，通道关闭时清理登记。
- Folia：全局调度线程按世界采样周期缓存世界名。每次采集从区域采样器读取同一轮有效的 `RegionStats`，不跨线程访问世界对象。缺失时区块数、实体数以 `-1` 表示不可用，统计恢复后随下一次指标采集更新；确实为零的计数不作降级。

---

## 8. 核心组件与数据流

```
[采集器 Collector]  ──submit 定时/事件──▶  [指标快照 / 启动画像]
   (平台实现)                                      │
                                ┌─────────────────┴─────────────────┐
                          [环形缓冲(实时)]                    [异步落盘(本地文件)]
                                │                                    │
                          [聚合:滑窗/分位/GC差分]                [历史/启动画像]
                                │
        ┌───────────────┬───────┴───────┬───────────────┐
   [游戏内命令]   [Prometheus /metrics]  [Web 面板]   [告警引擎]
```

- **采集器(api 接口,platform 实现)**:`MetricCollector#collect(): MetricSnapshot`,按平台/版本提供实现。
- **采集编排(core)**:用 `submit(period)` 定时驱动各采集器;主线程只取轻量值,聚合/遍历异步或限频。
- 周期性 JVM 采集只在 debug 且 `deadlock.enabled` 允许时请求死锁检测。管理面读取最近一轮的结果。关闭检测或 JVM 不支持时，快照记录 -1，告警引擎跳过这一项。控制台单次检查使用后台任务，与重载互斥，结果不回填周期快照。
- **存储**:高频指标进定容环形缓冲;启动画像与聚合后指标**异步落本地文件**(JSON/JSONL,原子写入,可配滚动与保留)。FR-11 是唯一例外：数据包取证经单写线程落本地 SQLite，驱动加载失败只降级取证；其余数据仍经 `MetricStore` SPI。`SwitchingMetricStore` 是唯一注入实现，默认委派本地文件，运行期最多安装一个第三方 `MetricStore`，关闭注册后原子回退本地文件。
  - 每轮异步采集先发布快照、更新内存缓冲并判定告警，最后交给历史存储。内置文件后端在投递时固定目标、清理策略和 JSONL 行，后台单写线程按顺序合并同一文件的相邻记录。跨天、切换实例或热重载不会重定向旧记录。
  - 正常无积压时立即写入。待写队列和正在处理的批次各最多 8 条。队列满时仅让异步采集任务等待空间，本轮告警已执行。最终停用时停止接收并唤醒等待者，最多等 3 秒排空，超时告警并允许后台继续写入。强制退出或磁盘持续故障不能保证最后一批持久化。第三方存储继续按原 SPI 单条委派。
- **聚合**:TPS 滑窗、MSPT 分位直方图(p50/p95/p99)、GC 累计值差分。
- **呈现**:命令/Prometheus/Web 三出口共享同一聚合结果;告警引擎按阈值判定。各 HTTP 监听器独立限制工作线程和队列，停止监听时回收执行器。MCP 工具执行前预留审计容量；诊断任务设置排队、结果保留和输出预算，详见 [MCP 资源限制](MCP.md#资源限制与调用结果)。
- **业务派发**：同步与异步请求共用有界执行池，异步调用直接执行 Provider，不在该池内另起等待任务。详情见 [业务接口](API.md#71-方法清单)。
- **开放接口**:① 读取 API(`api` 暴露只读数据访问,第三方经 `ServerProbeApi` 获取)② 存储 SPI(默认本地文件；`ServerProbeStorageApi` 返回可关闭的替换注册句柄)③ 导出端点(Prometheus/Web)。详见 PRD FR-08。

---

## 9. 启动剖析机制

| 指标 | 手段 | 覆盖范围 |
|---|---|---|
| 端到端总时长 | `ServerLoadEvent(STARTUP)` − `RuntimeMXBean.getStartTime()` | JVM 启动→服务就绪 |
| 本插件分段 | `@Awake(CONST/INIT/LOAD/ENABLE/ACTIVE)` 各阶段 `nanoTime` | 本插件视角 |
| 全部插件 onEnable | 解析 `logs/latest.log` 的 `Enabling X` 时间戳 | 所有插件(粗粒度) |
| 世界加载 | 世界事件 + 日志(`Preparing spawn area`) | 各世界 |
| (可选,M5)逐插件精确耗时 | premain agent 经 `ClassFileTransformer` 插桩 `SimplePluginManager` | 每个插件 load/enable(纳秒级) |
| (可选,M5)库下载耗时 | premain agent 插桩 `LibraryLoader.createLoader`(1.17+) | 各插件依赖在线下载 |
| (可选,M5)世界/配置/事件/命令耗时 | premain agent 插桩 `CraftServer.createWorld` / `YamlConfiguration.loadConfiguration` / `registerEvents` / `register` | 逐世界创建、逐配置加载、逐事件/命令注册(纳秒级) |
| (可选,M5)多线程折叠栈采样 | premain agent 对 `Server thread` / `Netty Server IO` / `ServerMain` 5ms 抓**完整调用栈**、折叠聚合 | 启动期"无日志卡顿"热点 + 调用层级(火焰图数据源) |
| (可选,M5)启动火焰图 + 嵌套时间线 | `/probe flamegraph` 由折叠栈/时间线生成自包含 HTML | 多层多线程火焰图 + 区间嵌套时间线 |
| (可选,M5)HTTP/TCP 外呼监控（仅 debug） | premain agent 插桩 `HttpURLConnection.getInputStream` + `Socket.connect` | 哪个插件/代码发起对外请求、目标、耗时、响应码、(脱敏)参数 |
| (可选,M4)精确插桩 | `@Surgeon` 在 CONST 阶段注册 `@Lead`/`@Trail` 到 `enablePlugin`；`incision.enabled=true` 时 advice 采集，Incision 生命周期自动卸载 | 逐插件精确启用耗时写入 `StartupProfile`；默认关闭时不记录 |

**盲区(及其补法)**:服务端 bootstrap(DFU/注册表)早于任何插件加载,普通插件不可见,只能整体时长对比。**ServerProbe 自身加载前的盲区**(早于本插件 onEnable 的插件计时、库下载、无日志卡顿)可由**可选的 premain Java Agent**补上(命令行 `-javaagent` 手动启用,见 §13);代价是需手动加启动参数,不加则纯插件模式正常工作。

---

## 10. 运行时加载与装配

四层门控,叠加使用,核心思想"编译期 `compileOnly` + 运行期探测后再触碰":

1. **`@PlatformSide`**:平台级,IOC 扫描只在匹配平台实例化。
2. **`MinecraftVersion` + `nmsProxy` 版本后缀**:版本级,只反射加载当前版本的 Impl,其余 Impl 类存在但永不链接。
3. **`Class.forName` 探测**:特性级(Folia 即用此法),专有类型仅在探测为真的分支被触碰。
4. **面向接口 + 运行时装配**:契约在 `api`/`core`,实现在 `platform-*`,通过 `nmsProxy`/服务发现/反射在运行时绑定;核心编译期不依赖实现。

---

## 11. 关键技术决策记录(ADR)

> 决策正文已迁移为独立文件,见 [`adr/`](adr/)(**单一真源**)。下表仅作索引(决策 + 状态 + 链接);新决策递增追加。

| # | 决策 | 状态 | 链接 |
|---|---|---|---|
| ADR-1 | 探针主体用纯 API+JMX+采样,不用 Java Agent(否决运行时 self-attach) | 已接受 | [0001](adr/0001-probe-core-no-java-agent.md) |
| ADR-2 | 方法级插桩(如需)选 Incision 而非裸 ASM,默认关闭+先 PoC | 已接受 | [0002](adr/0002-method-instrumentation-incision-not-asm.md) |
| ADR-3 | 核心 Java 8 字节码,胶水按需抬 toolchain | 已接受 | [0003](adr/0003-core-java8-bytecode.md) |
| ADR-4 | Folia 调度直接用 TabooLib `submit` | 已接受 | [0004](adr/0004-folia-scheduling-via-taboolib-submit.md) |
| ADR-5 | TPS/MSPT 自研 `ServerTickSampler` 抽象 | 已接受 | [0005](adr/0005-tps-mspt-self-built-sampler.md) |
| ADR-6 | 单 jar 多端分发 | 已接受 | [0006](adr/0006-single-jar-multi-platform.md) |
| ADR-7 | 存储用本地文件 + 开放接口,不用数据库 | 已接受 | [0007](adr/0007-local-file-storage-no-database.md) |
| ADR-8 | 运行期火焰图不自研(并用 spark),启动期火焰图自研 | 已接受 | [0008](adr/0008-startup-flamegraph-self-built-runtime-spark.md) |
| ADR-9 | 代理端暂不联动汇总,各端独立 | 已接受 | [0009](adr/0009-proxy-independent-no-cross-server-aggregation.md) |
| ADR-10 | 依赖策略:允许按需引入轻量依赖,逐个确认 | 已接受 | [0010](adr/0010-dependency-policy-lightweight-on-demand.md) |
| ADR-11 | 为补加载前盲区做可选的 premain Java Agent 增强(默认不启用) | 已接受 | [0011](adr/0011-optional-premain-startup-agent.md) |
| ADR-12 | HTTP/TCP 外呼监控插桩 JDK 层,而非逐个 HTTP 客户端库 | 已接受 | [0012](adr/0012-outbound-http-tcp-monitor-jdk-instrumentation.md) |
| ADR-13 | api 模块改用纯 Java(Lombok),支持任意 Kotlin/Java 消费方 | 已接受 | [0013](adr/0013-api-pure-java-for-broad-consumer-compat.md) |
| ADR-14 | JSON 编解码经可换适配器(`core/json` 的 `JsonCodec`/`Json`),默认后端 nightconfig 零依赖;细化 ADR-10 的「用 gson」 | 已接受 | [0014](adr/0014-json-codec-adapter.md) |
| ADR-15 | 监控探针演进为 JianManager 业务对接 agent(对外单 agent、对内监控/业务分层、事故域隔离) | 已接受 | [0015](adr/0015-business-integration-agent.md) |
| ADR-16 | 背包业务对接的物品传输契约(结构化物品过桥、读富写以 nbtBase64 为准、JSON 门面承载) | 决策 1/2 被 ADR-17 取代 | [0016](adr/0016-inventory-business-item-transport.md) |
| ADR-17 | 背包对接随 AllinInventorySync 2.0.0 写门面分区字节化调整(物品写暂不提供并明确降级、读 / 属性写 / 事件保留、DTO 位置参构造) | 已接受 | [0017](adr/0017-inventory-write-degraded-byte-facade.md) |
| ADR-18 | 内置业务集成使用独立 Gradle 模块 | 已接受 | [0018](adr/0018-built-in-business-integration-modules.md) |
| ADR-19 | 数据包取证使用受限 SQLite 例外 | 已接受；驱动分发被 ADR-27 细化 | [0019](adr/0019-network-forensics-sqlite-exception.md) |
| ADR-20 | Folia 指标以已观测 region tick 事件采样 | 已被 ADR-23 取代 | [0020](adr/0020-folia-observed-region-tick-events.md) |
| ADR-21 | Velocity 采用双 API 兼容源集与 Java 8 入口 | 已被 ADR-26 取代 | [0021](adr/0021-velocity-dual-api-compatibility.md) |
| ADR-22 | ServerProbe MCP 控制面内嵌最小 Arthas 运行闭包 | 已被 ADR-24 取代 | [0022](adr/0022-mcp-embedded-arthas-control-plane.md) |
| ADR-23 | Folia 已观测 region 从真实 tick 线程直接识别 | 已接受 | [0023](adr/0023-folia-current-region-identity.md) |
| ADR-24 | 内嵌 Arthas 运行闭包改用官方 3.1.1 | 已被 ADR-25 取代 | [0024](adr/0024-arthas-311-runtime-closure.md) |
| ADR-25 | Arthas 按 JVM 选择双运行时闭包 | 已接受 | [0025](adr/0025-arthas-dual-runtime-compatibility.md) |
| ADR-26 | Velocity 采用共享源码与双实际兼容编译门 | 已接受 | [0026](adr/0026-velocity-shared-source-dual-compile-gates.md) |
| ADR-27 | SQLite JDBC 驱动改为发行 jar 内嵌闭包 | 已接受 | [0027](adr/0027-sqlite-jdbc-embedded-runtime-closure.md) |
| ADR-32 | Kotlin 运行时环境内嵌发行 jar | 已接受 | [0032](adr/0032-kotlin-runtime-embedded.md) |
| ADR-33 | Folia global region tick 口径与映射无关桥接 | 已接受；局部取代 ADR-0005 的 Folia 全局实现与 ADR-0023 的「全局 N/A」后果 | [0033](adr/0033-folia-global-region-and-mapping-agnostic-bridge.md) |
| ADR-34 | 版本由 `-Pversion` / Git 标签派生，master 合并后产出滚动 snapshot，dry-run 无副作用 | 已接受 | [0034](adr/0034-tag-derived-version-and-master-snapshot.md) |

> ADR-11 的详细**技术论证**见下文 §13(架构叙述视角);其**决策记录**见 [ADR-11](adr/0011-optional-premain-startup-agent.md)。

---

## 12. 构建与打包

- **单 jar**:沿用现有 `plugin/build.gradle.kts` 的 `taboo(project(...))` + `from(sourceSets.output)` 合并模式;新增模块同步追加两行。
- **多 toolchain 混装**:不同 major version 的 class 可共存于一个 jar;按需加载保证低版本 JVM 永不触碰高版本 class,不会 `UnsupportedClassVersionError`。
- **不额外 shadowJar relocate**:TabooLib 插件已接管 relocate/IOC-takeover。
- **构建命令**:`./gradlew build`(发行,不含 TabooLib 本体)、`./gradlew taboolibBuildApi -PDeleteCode`(开发,含本体)。

#### IoC 构建期索引与发行校验

根工程的插件声明和 `build-logic` 的实现依赖都固定使用 IoC Gradle 插件 0.2.2，运行库保持 1.3.1。分析任务生成主模块的 `META-INF/taboolib-ioc/index-v1.txt`。各模块存在同名资源，最终多平台包必须包含主模块聚合结果。

`:plugin:verifyIocIndex` 接入 `:plugin:check`。TabooLib 完成重定位后，校验任务检查最终 JAR 内索引唯一、非空且与本次生成的文件一致，按实际类注解核对组件、注入字段和生命周期声明，再使用成品自己的读取器逐类验证组件是否可见。检查不依赖固定组件数。更换索引格式或新增构造器注入时，应先确认写入器完整支持对应语义并更新校验。

日志路径接口在聚合包里有多个候选。各适配器经平台门控后注入同一个日志工具类型，在构造后绑定自身。这样日志工具无需从多候选接口中选取可选字段，提供者条目缺失时由容器对该类执行反射回退。

校验任务在独立类加载器内提供平台识别标记和必要的外置框架桩，调用成品的平台门控、组件定义解析、容器注入和销毁流程。仅装配日志路径提供者、工具注册表和日志工具。Bukkit（含 Paper、Folia）、BungeeCord 和 Velocity 分别核对完整索引、缺少索引、缺少指定类条目、版本无效及提供者类不可见。可用时必须只有一个匹配实例，实际注入对象须与其相同。提供者不可见时不注册日志工具，容器停用后不得残留注册。模拟的异常索引仅用于验证运行期兼容路径，发行包本身仍须通过完整性校验。真实日志读取与平台生命周期另在隔离实例验收。

### 12.1 版本解析与发布产物

版本解析遵循 [ADR-0034](adr/0034-tag-derived-version-and-master-snapshot.md)：显式 `-Pversion` 优先，其次读取当前提交的正式 `vX.Y.Z` 标签；无精确标签时生成 `0.0.0-dev.<short_sha>` 滚动开发版本，不绑定下一正式版本；无法读取 Git 提交时使用 `0.0.0-dev.local` 开发兜底。根 `gradle.properties` 保留历史构建兼容所需的其他属性，不再作为可变版本真源。

- **master 合并构建**：只对已合并到 `master` 的提交产出滚动 snapshot，记录提交 SHA、分支和版本来源，不创建 GitHub Release。
- **正式标签构建**：维护者确认 PR 已合并且 CI 通过后，在最新 `master` 提交上创建 `vX.Y.Z`；标签发布只构建和创建对应 Release，**不自动合并 PR**。
- **dry-run**：只解析版本、检查分支/tag/历史并预览摘要，不写 Release、不推送或移动 tag、不改变远端状态。
- **历史口径**：`v0.8.0` 及更早版本继续按当时的静态版本字段记录；新流程不改写历史发布事实。

---

## 13. 启动期 Java Agent(可选增强,ADR-11 详述)

> **定位**:与"丢进 `plugins/` 即用的纯 API 主体"**并存**的一个**可选、需手动 `-javaagent` 启用的高精度增强**,专补 ServerProbe 自身加载前的盲区。默认不启用;启用失败一律静默降级,绝不影响插件正常工作,绝不崩 JVM。**当前仅 M5 Bukkit 端、仅 1.21.4 Paper 单端真机验证。**

### 13.1 为何要它,以及它与 §5.1 / ADR-1 的调和

§5.1 与 ADR-1 的结论是"**探针主体**不引入 Java Agent",否决的是**裸 ASM + 运行时 self-attach**——那种方式在 Paper/JDK21+ 默认禁用(`-XX:-EnableDynamicAgentLoading` 拦截、JEP 451 对自挂载发警告/后续将拒绝),脆弱且高危。

本 agent **不属于被否决的对象**:它是**命令行 premain agent**,由 JVM 在**启动期**(`main` 之前)经 `-javaagent:plugins/ServerProbe.jar` 加载,走的是标准 `premain` 入口,**不是 self-attach**。premain 路径不受 JEP 451 约束,在 Paper + JDK21/24 上**零警告**。因此:
- **主体仍是纯 API**——不加 `-javaagent` 时,ServerProbe 是一个普通插件,所有既有能力照常工作。
- **agent 是叠加在主体之上的可选增强**,只在用户主动加启动参数时生效,用来拿主体(纯 API)**拿不到**的数据:ServerProbe 自己 onEnable 之前发生的事。

它补的三类盲区(均为本插件加载前、纯 API 不可见):

| 能力 | 手段 | 相对纯 API 的优势 | 1.21.4 真机 |
|---|---|---|---|
| 逐插件 load/enable 精确耗时 | premain `ClassFileTransformer` 插桩 Bukkit `SimplePluginManager` | 纳秒级,优于日志解析的秒级,且覆盖本插件之前加载的插件 | ServerProbe onEnable 实测 0.3s,日志解析口径为 1.0s |
| 库下载耗时 | 插桩 `LibraryLoader.createLoader`(1.17+) | 量化"依赖在线下载"这一常见慢启动根因 | 通过 |
| 主线程栈采样 | 按线程名 `"Server thread"` 周期抓栈 | 抓启动期"无日志卡顿"的热点,日志/计时都看不到 | 首位热点 `ClassLoader.loadClass`(455 次) |

### 13.2 形态:二合一 jar

`ServerProbe.jar` **同一个产物**既是 `plugins/` 下的插件,又是 `-javaagent` 的 agent(清单含 `Premain-Class`)。启用方式 = 启动命令加 `-javaagent:plugins/ServerProbe.jar`;**不加则纯插件模式**,功能完整。无需第二个 jar、无需改插件部署位置。

### 13.3 技术要点:ASM 依赖与跨 ClassLoader 通道

- **唯一新依赖 ASM**:premain 期需在字节码层面插桩,引入 ASM;**relocate 到 `...agent.shadow.asm`**,与服务端/其他插件隔离,避免版本冲突。这是本增强带来的**唯一一个新的第三方依赖**。
- **跨 ClassLoader 通道——`ProbeAgentBridge` 放 bootstrap ClassLoader**:插桩进去的字节码运行在被插桩类的 CL(如服务端 CL),而插件逻辑在 TabooLib 的插件 CL,两者天然隔离。为让"插桩字节码 + 插件反射读取 + 栈采样"共享**同一份**计时数据,premain 经 `Instrumentation#appendToBootstrapClassLoaderSearch` 把一个极薄的 `ProbeAgentBridge` 放到 **bootstrap CL**——它对所有 CL 全局可见,三方都引用同一份。
- **顶层 `catch(Throwable)` 兜底**:`premain` 全程被顶层 `try/catch(Throwable)` 包裹,任何异常只静默降级为"agent 未生效",**绝不向上抛、绝不崩 JVM**。

### 13.4 诚实记两个 bootstrap CL 真机坑(宝贵教训)

bootstrap CL 通道的边界很窄,真机踩过两个坑,记录以备后人:

1. **插桩字节码直接引用 Bridge → `NoClassDefFound`**:最初让被插桩类里的字节码直接 `import`/引用 `ProbeAgentBridge`,但 Bridge 尚未对那个 CL 可见,链接时 `NoClassDefFoundError`。**根因**:被插桩类的 CL 看不到放在别处的 Bridge。
2. **把整个 agent 子树 append 到 bootstrap → app↔bootstrap `IllegalAccessError`,崩 JVM**:为"解决"上一个坑,一度把整个 agent 包子树都 `appendToBootstrapClassLoaderSearch`。结果 bootstrap CL 里的类去访问仍在 app CL 的类(双向跨界),触发 `IllegalAccessError` 直接**崩 JVM**——违背"绝不成为事故源"。

**终解**:**只** append 极薄的 `ProbeAgentBridge`(纯数据中转,不反向依赖 app CL 任何东西)到 bootstrap CL,插桩字节码只与这个 Bridge 交互;再叠加 premain 顶层 `catch(Throwable)` 兜底。两坑的共同教训是:**bootstrap CL 上只放"零反向依赖、对所有 CL 安全可见"的最小桥接类,多放一寸都可能把单向隔离破坏成双向越界。**

### 13.5 范围与降级

- **M5 先 Bukkit 端**。插件计时、库下载、主线程栈采样均走 Bukkit 路径。
- **Folia**:无单一主线程,**主线程栈采样降级标 N/A**(此场景引导用 spark);插件计时复用 Bukkit 路径。
- **BungeeCord**:推迟,本阶段不做。
- **真机覆盖(诚实边界)**:仅 **1.21.4 Paper 单端**全通——`Done` 正常、逐插件精确耗时正确、栈采样正常、无 `IllegalAccessError`/`NoClassDefFound`、不破坏启动;**其他端(1.8 / Folia / BungeeCord)未逐一真机**。

## 14. 托管模式（0.8.0 起）

> 需求：FR-42~FR-47；规格：`docs/specs/managed-mode.md`（行为）与 `docs/specs/mcp-over-bridge.md`（对接）。

### 14.1 一个开关、两种模式

探针有且只有两种运行模式，**由身份文件是否存在机械判定**，配置项不参与判定：

| 模式 | 判定 | 连接目标 | 本地监听面 | 配置真源 |
|---|---|---|---|---|
| 托管 | `plugins/ServerProbe/agent-identity.json` 存在且可解析 | 身份文件的 `endpoint` / `credential` / `instanceId` | **默认全部关断**（metrics/web/mcp）。v0.8.0 后仅 MCP 增加例外：本机显式配置 `mcp.managed-loopback-enabled=true` 且 `mcp.host` 为回环地址才允许额外监听 | 托管缓存 > 当前模式覆盖 > 公共配置 > 默认值 |
| 独立 | 无身份文件（或解析失败） | `bridge.*` 配置（若启用） | 由 `metrics/web/mcp.enabled` 决定 | 当前模式覆盖 > 公共配置 > 默认值 |

存量部署（有 `bridge` 段、无身份文件）在首次启动时**自动迁移**：生成身份文件 + 备份 `config.yml.bak.<时间戳>` + 移除 `bridge` 段，幂等可重跑。

### 14.2 组件与线程

```
ControlPlaneModeService  ── 后台线程判定模式（读身份文件/迁移），awaitReady 放行等待方
   ├─ ManagedConfigResolver ── ProbeConfig 全部键的取值来源（托管缓存 > 当前模式覆盖 > 公共配置 > 默认值）
   ├─ ManagedConfigService  ── config_push 应用 + config_state 上报（仅托管）
   ├─ MetricPushService     ── metric_snapshot 周期推送 + metrics_now
   ├─ McpBridgeService      ── core.mcp（JSON-RPC over bridge，仅托管且 mcp.enabled）
   └─ BridgeClient          ── 反向 WS 连接；托管目标由身份文件驱动
LocalListenerGate  ── 托管默认关断 metrics/web/mcp，仅本机显式开启的回环 MCP 可例外绑定
```

主线程零阻塞：所有判定、装配、应用、推送都在后台/池线程；`config_push` 由桥的命令池执行，自检等待有硬上限。

桥在装配状态路由时通过 TabooLib 读取宿主加载的插件版本，查询只使用内存中的版本值。托管桥和 HTTP 共同导出快照采样时刻及 JVM 进程占用核数。采集器仅保留上次 CPU 时间与单调时钟的读数，首拍和缺测时重建基线。由 Worker 使用宿主逻辑核数归一，避免将容器配额当作宿主容量。Folia 的白名单读取只访问全局名单，沿用 `serverops` 主线程调度入口。面板只读标志和旧治理增删指令复用同一平台写入判定，托管身份晚到时仍保留原有快照入口的写入限制。字段定义见 [桥接口](API.md#7-业务桥-apibusinesshostfr-35--fr-38--fr-40)。

桥连接、指标上报、配置同步和桥接 MCP 在各自的后台线程等待同一次模式判定，停机时可取消。等待超时仍视为未决，不使用残留的本地地址建立连接。确认托管后从同一份身份读取地址和凭据，建连和重连都不会再次重载共享的 `config.yml`，以免其他组件读到重载过程中的空配置。仅独立模式按本地开关启动桥，并在每次连接前重读本地凭据。各功能原有开关仍然生效。

运行模式与托管身份相互独立。`RuntimeConfigHooks` 在后台串行应用文件重载、临时调试开关和托管推送。各组件按有效参数调整已有任务，取消后仍到达的旧回调无法发布新一轮 CPU 窗口。只有本地桥接线路参数改变时才重建连接。端口、凭据、写权限与逐包取证不接受模式覆盖。可调整的参数见[运行模式](wiki/Configuration.md)。

### 14.3 失败语义

- 配置应用失败 → 自动回退上一版，回执 `failed` 并带中文原因（缓存不被污染）；
- 桥断 → 经桥的指标推送与 MCP 调用不可用，控制面须显示“不可用”而非旧值；已显式启用的本机回环 MCP 不依赖桥连接；
- 凭据被拒（401/403）→ `config_state.connection=unauthorized`，**不降级到文件配置**（避免"以为托管着"的认知分裂）。
