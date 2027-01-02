
pluginManagement {
    repositories {
        maven("https://maven.wcpe.top/repository/maven-public/") { content { includeGroupByRegex("top[.]wcpe[.]taboolib([.].*)?") } }
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
        maven("https://repo.wcpe.top/repository/maven-public/")
    }

    plugins {
        // 与 build-logic 的实现依赖对齐，确保发行 JAR 带上运行期索引。
        id("top.wcpe.taboolib.ioc") version "0.2.2"
    }
}

// 依赖解析统一收口到本处声明的仓库(PREFER_SETTINGS):忽略各工程 / 插件运行期注入的仓库。
// 起因:io.izzel.taboolib 插件硬编码向工程注入 repo.spongepowered.org/maven 镜像,该站近期持续 522
// (Cloudflare 源站超时);Gradle 解析依赖一旦命中其 5xx 即整体中止、不回退其它仓库,致探针构建失败。
// 在此集中声明全部健康仓库(不含 spongepowered),令插件注入的死镜像被忽略;所需制品均可正常解析:
// asm→mavenCentral / aliyun,taboolib-ioc→repo.wcpe.top,taboolib 框架与 ink.ptms.core→tabooproject。
// 公共仓库(mavenCentral / aliyun)置于最前:任一私仓(如 wcpe.top)对个别制品返回 5xx 时,
// 若其排在前面会导致 Gradle 中止不回退(detekt 工具依赖 kotlin-compiler-embeddable 曾因此解析失败)。
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    val velocityApi4RepositoryFallback = providers.gradleProperty("velocityApi4RepositoryFallback").isPresent
    repositories {
        maven("https://maven.wcpe.top/repository/maven-public/") { content { includeGroupByRegex("top[.]wcpe[.]taboolib([.].*)?") } }
        mavenLocal()
        // Mojang 原始库完整托管 DataFixerUpper，聚合仓库缺少目标 jar 时优先从此处解析。
        maven("https://libraries.minecraft.net/") {
            content {
                includeGroup("com.mojang")
            }
        }
        // 聚合仓库仅镜像 NMS 坐标的 POM，mapped 与 universal jar 从原仓库完整解析。
        maven("https://repo.tabooproject.org/repository/releases/") {
            content {
                includeGroup("ink.ptms.core")
            }
        }
        if (velocityApi4RepositoryFallback) {
            maven("https://repo.wcpe.top/repository/maven-public/")
        }
        mavenCentral()
        maven("https://maven.aliyun.com/repository/central")
        maven("https://repo.wcpe.top/repository/maven-public/")
        maven("https://repo.tabooproject.org/repository/releases/")
        maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/")
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://oss.sonatype.org/content/repositories/snapshots/")
        maven("https://jitpack.io")
        // PaperMC 系服务端(paper-api/folia-api)传递依赖的 bungeecord-chat 只在 PaperMC 仓库完整可用：
        // 聚合镜像与各公共仓库均缺该坐标的 jar，若元数据先命中别处会导致“有 POM 无 jar”解析失败。
        // 故对该模块启用 exclusiveContent，强制只从 PaperMC 仓库解析。
        exclusiveContent {
            forRepository { maven("https://repo.papermc.io/repository/maven-public/") }
            filter { includeModule("net.md-5", "bungeecord-chat") }
        }
    }
}

rootProject.name = "ServerProbe"

// convention 插件（included build）：serverprobe.base / serverprobe.e2e-harness /
// serverprobe.bundle / serverprobe.e2e-verification 的实现所在
includeBuild("build-logic")

include("api")
include("compile-stubs")
include("platform:platform-bukkit-paper")
include("platform:platform-bukkit-nms")
include("project:core")
include("platform:platform-bukkit")
// Folia region 采集与全局 tick 采样实现：Java 17 编译（直接依赖服务端产物，
// TickData 的嵌套类型是 record），产物合入发行 jar。
// 与主模块的 Java 8 目标隔离，只在 Folia 上经运行时装配加载。
include("platform:platform-bukkit-folia")
include("platform:platform-bungee")
include("platform:platform-velocity")
include("diagnostics:diagnostics-arthas")
include("plugin")

// E2E 验收桩（原独立 Gradle 工程收编为子项目，产物仍为 mc-testkit-*-harness jar）
include("e2e:fixture-core")
include("e2e:harness")
// Folia 服务端内部类型访问（Java 17，直编 folia-server）：类被主 harness 打进同一 jar，
// 调用点由 Folia 平台门保护（JVM 延迟链接保证非 Folia/旧版本服务器不触碰）。
include("e2e:harness-folia")
include("e2e:harness-managed-bungee")
include("e2e:harness-managed-velocity")
include("e2e:harness-network-bukkit")
include("e2e:harness-network-bungee")
include("e2e:harness-network-velocity")
include("e2e:harness-velocity-matrix")
include("e2e:harness-mcp-bukkit")
include("e2e:harness-mcp-bungee")
include("e2e:harness-mcp-velocity")
include("e2e:harness-mcp-java8")
// 桥链路压测桩（外置插件）：不改 ServerProbe 内部，通过公开 API 注洪峰并采集延迟分位。
include("e2e:harness-bridge-load")
