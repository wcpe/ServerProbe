/**
 * Folia region 采集与全局 tick 采样实现（**Java 17 字节码**）。
 *
 * ## 为什么单独成模块
 *
 * 本模块直接编译期引用 Folia 服务端内部类型（`ThreadedRegionizer` / `TickRegions` /
 * `TickData` / `RegionizedServer` / `MinecraftServer`），它们在 Paper/Spigot 上不存在，
 * 链接即失败。故与主模块隔离：主模块只持有 Java 8 可见的接口，运行时按 `Folia.isFolia`
 * 装配本模块的实现类。
 *
 * ## 为什么直接依赖服务端产物（不用编译期桩）
 *
 * 历史上为了维持 Java 8 字节码，曾用 `src/stub` 手写同签名桩绕过「record 类型的父类
 * `java.lang.Record` 在 Java 8 不存在」的编译死路。这既引入了桩形状漂移风险（服务端
 * 成员一改名即运行期 NoSuchMethodError），又掩盖了真实依赖关系。Folia 本身只运行在
 * Java 17+（1.20.1 起 17，1.20.5+ 要求 21），故本模块直接 compileOnly 真实服务端产物、
 * 以 Java 17 为目标编译。
 *
 * ## 映射无关
 *
 * 实现只编译期绑定 `io.papermc.paper.threadedregions` 补丁类型（Folia 自有包，不参与
 * Mojang↔Spigot 映射变换）；必须穿过 `net.minecraft` 的少数接触点（世界句柄、regionizer 字段、
 * 中心区块坐标）由 `FoliaRegionBridge` 在运行时按实际成员解析。因此同一份字节码兼容
 * Mojang/Spigot 等任意映射，不需要按映射系拆变体模块。
 *
 * 字节码门禁对本模块单独豁免（`platform-bukkit-folia` 条目与 jar 内 `bukkit/folia/impl/`
 * 前缀）：Java 8 服务器加载不到这些类（平台门保证），高版本字节码不构成兼容性风险。
 *
 * ## 平台隔离
 *
 * 本模块的 class 在 Paper/Spigot 上**不会被加载**（装配点在 `Folia.isFolia` 为 false 时
 * 直接返回），因此其中的 Folia 类型引用不会触发 `NoClassDefFoundError`。
 */
import java.io.File

plugins {
    kotlin("jvm")
    id("io.gitlab.arturbosch.detekt")
}

dependencies {
    // 只依赖主模块的接口（Java 8 产物），不依赖其实现
    compileOnly(project(":platform:platform-bukkit"))
    // API 契约（TickSample / ServerTickSampler）：全局 tick 采样器实现要用
    compileOnly(project(":api"))
    // core 的 ProbeLogger（纯日志门面）：降级告警输出用
    compileOnly(project(":project:core"))
    // Folia 服务端内部类型：ThreadedRegionizer / TickRegions / TickData / RegionizedServer。
    // 运行期由服务端自身提供，不进发行 jar。选 mojang-mapped 只是编译便利：实现只编译期绑定
    // threadedregions 补丁类型（跨映射同名），net/minecraft 接触点全部运行时解析（见 FoliaRegionBridge）。
    compileOnly("cn.allinmc:folia-server:${property("folia.server.version")}:mojang-mapped")
    // Folia 公开 API：scheduler 子包（RegionScheduler / EntityScheduler / GlobalRegionScheduler）。
    // 服务端产物含实现类但不含这套 API 的编译期签名，故两者都要。
    compileOnly("cn.allinmc:folia-api:${property("folia.api.version")}")
    // Bukkit API（World / Location / Bukkit）：与主模块同一来源。
    compileOnly("ink.ptms.core:v12004:12004:universal")
    // taboolib 的 Folia 调度器封装（FoliaExecutor / BukkitPlugin）：与主模块同一版本来源。
    // 版本取自根 gradle.properties 的 taboolib.version——本模块不套 serverprobe.base，
    // 无法继承约定里的 version{taboolib=...}，只能引用同一变量。
    compileOnly("io.izzel.taboolib:common-platform-api:${property("taboolib.version")}")
    compileOnly("io.izzel.taboolib:platform-bukkit:${property("taboolib.version")}")
    // 坐标解析与映射无关字节码守护的单测（不依赖真实服务端）
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // 桥接层行为测试需要在测试编译与运行期解析真实 Folia 类型；生产依赖仍保持 compileOnly。
    testImplementation("cn.allinmc:folia-server:${property("folia.server.version")}:mojang-mapped")
    testImplementation("ink.ptms.core:v12004:12004:universal")
    // Bukkit 接口动态代理的静态类型初始化与 platform-bukkit 测试使用同一 Guava 版本。
    testImplementation("com.google.guava:guava:33.8.0-jre")
}

tasks.test {
    useJUnitPlatform()
    // 测试只读接收 main 的全部 Java/Kotlin class 输出根，避免只取当前类的 codeSource 漏扫。
    val mainClassesDirs = project.extensions.getByType<org.gradle.api.tasks.SourceSetContainer>()
        .getByName("main")
        .output
        .classesDirs
    systemProperty(
        "serverprobe.folia.mainClassesDirs",
        mainClassesDirs.files.joinToString(File.pathSeparator) { it.absolutePath },
    )
}

// Java 17 字节码：Folia 1.20.1 起运行于 Java 17+，record 类型直接引用；
// Java 8 服务器永远不会加载本模块的类（平台门保证），无需为它维持 major 52。
configure<JavaPluginExtension> {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

// Folia 模块不套 Java 8 基础约定，但静态检查仍与其他模块共用同一规则配置。
configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
}
tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "17"
}
