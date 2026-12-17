# ADR-5：TPS/MSPT 自研 `ServerTickSampler` 抽象

## 状态
已接受

## 背景
现状追认：本决策早于本次 SDD 逆向即已成立，依据 docs/ARCHITECTURE.md §11 补记为独立 ADR。

TPS/MSPT 是运维探针的核心服务器指标，但 TabooLib 完全不封装 TPS/MSPT，且其获取方式在不同环境差异很大：Paper 有 `Bukkit.getTPS()`/`Bukkit.getAverageTickTime()`，老版本/纯 CraftBukkit 无 `getTPS()`（需 `nmsProxy` 读 `MinecraftServer.recentTps[]` 或自建 tick 采样），而 Folia 无全局 TPS（per-region 语义）。因此需要一层能同时覆盖多版本与 Folia 的统一抽象（见 ARCHITECTURE.md §7.3、PRD §5.4 / §11 / §12）。

## 决策
自研 `ServerTickSampler` 抽象接口，按环境提供多实现（Paper 用原生 API、低版本 `nmsProxy`/自建采样兜底、Folia 用原生 TickData 读 global region 的 tick 健康度 + per-region 明细）。

> **修订（2026-12）**：Folia 路径不再标 N/A。Folia 的 global region（时间/天气等非区域化工作所在的时间片）维护与 region 同构的 5 个时间窗 `TickData`，其 `getTickReport1m/5m/15m` 是官方 `/tps`（server health）命令的全局行口径。「全局 TPS/MSPT」栏位改报 global region 的 tick 健康度（source=`FOLIA_GLOBAL_REGION`）；它不含各 region 的计算负载，逐 region 明细仍由 ObservedRegionMetrics 承担。
>
> **修订（2026-12-17，映射无关实现）**：Folia 的 region 采集实现改为**直接编译期依赖**服务端产物（`cn.allinmc:folia-server`+`folia-api`），但只编译期绑定 `io.papermc.paper.threadedregions` 补丁类型（`ThreadedRegionizer`/`TickRegions`/`TickData`——Folia 自有包，不参与 Mojang↔Spigot 映射变换，成员名跨映射一致），不再用 `nmsProxy` 反射或编译期桩，也不按映射系拆变体模块：
>
> - `platform-bukkit-folia`（唯一实现，`FoliaRegionReaderImpl`）：枚举、TickData、RegionStats 全部编译期直编；
> - 必须经过 `net.minecraft` 的少数接触点——世界句柄（`CraftWorld#getHandle`，跨 CraftBukkit 版本稳定）、`regioniser` 字段（Folia 补丁字段，跨映射同名）、中心区块坐标（`ChunkPos` record 访问器 `x()/z()` / 字段 `x/z`、`ChunkCoordIntPair` 字段 `e/f`，未知映射走「恰好两个 int 实例字段」顺序兜底）——由 `FoliaRegionBridge` 在运行时按实际成员解析。
>
> 背景：同一次真机验收发现 1.20.1 生产 reobf 运行时是 Spigot 映射，按 Mojang 映射硬编码的实现（`ServerLevel`/`getAllLevels`/`ChunkPos.x,z`）在该运行时加载即 `NoClassDefFoundError`（被 `runCatching` 静默吞掉导致 `observedRegions` 全空），而单测/e2e 用 Mojang 映射的 Folia 1.21.4 全绿；且 `getCenterChunk()` 的返回类型在两套映射里连类名都不同——**编译期绑定任何一套映射都不可能通吃所有映射**，故解析下沉到运行时。实现字节码零 `net/minecraft` 引用，由 `FoliaRegionBridgeTest` 的字节码扫描守护；解析失败抛 `FoliaRegionAccessError`（`LinkageError`）一次性熔断，绝不静默吞成空数据。`platform-bukkit-folia` 因此是 Java 17 toolchain 的例外（直调服务端 record/补丁类型，只在 Folia 上经平台门装配，Java 8 服务器永不加载）。详见 `docs/specs/folia-observed-regions.md` 修订注记。

## 理由
- TabooLib 不封装 TPS/MSPT，无现成能力可直接复用。
- TPS/MSPT 的获取需同时满足多版本兼容与 Folia per-region 语义，自研抽象接口 + 多实现是收敛这些差异的清晰方式；各实现还可统一以 JMX 兜底。

## 后果
- 正面：TPS/MSPT 的版本与平台差异收敛在 `ServerTickSampler` 多实现内部，业务侧面向统一接口；Folia 的全局栏位以官方口径呈现 tick 健康度而非误导性的空值，逐 region 明细由 per-region 观测独立承担。
- 负面/约束：需自行维护多实现并保证各版本/平台正确性，TPS/MSPT 是唯一需版本分支的关键采集点；`FOLIA_GLOBAL_REGION` 的语义是「global region 时间片健康度」，不是整台服务器的负载，呈现层须据 source 区分语义。

## 备选方案
- **依赖第三方**：现成第三方方案难以同时满足本项目的多版本 + Folia 兼容需求，且会引入额外依赖面。否决。
