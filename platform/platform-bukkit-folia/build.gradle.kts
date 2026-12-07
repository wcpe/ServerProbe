/**
 * Folia region 采集实现（Java 17 编译）。
 *
 * ## 为什么单独成模块且不套 serverprobe.base
 *
 * Folia 1.20.1 的 `TickData` 用 `record` 声明嵌套类型（Java 16+），Java 8 编译器无法引用。
 * 而主模块 `platform-bukkit` 必须保持 Java 8 字节码（发行物要兼容 1.8–1.21 全矩阵服务端）。
 * 故把这段实现拆出来单独编译，产物由 `plugin` 模块合入发行 jar。
 *
 * 架构规范：Java 8 核心绝不反向依赖高版本模块产物——主模块只依赖 `FoliaRegionReader`
 * 接口（Java 8 可见），运行时经 `FoliaRegionReaderLoader` 按名装配本模块的实现类。
 *
 * ## 为什么是 Java 17 而不是 21
 *
 * TabooLib 在运行期会用**服务端自带的 ASM** 改写插件类（relocate 与代理装配）。Folia 1.20.1
 * 服务端内置 asm-9.4，它最高只认到 Java 20（major 64）——本模块若用 Java 21 编译
 * （major 65），服务端加载时会抛：
 *
 * ```
 * IllegalArgumentException: Unsupported class file major version 65
 *   at org.objectweb.asm.ClassReader.<init>(ClassReader.java:199) ~[asm-9.4.jar:9.4]
 * ```
 *
 * 而 `record` 从 **Java 16** 就已支持，Java 17（major 61）完全够用且远低于 asm-9.4 的上限。
 * 注意这与项目自身依赖的 ASM 版本无关：项目里升级到 9.11.1 的 asm 只在构建期与 agent
 * 内部使用（且已 relocate 到 `agent.shadow.asm`），管不到服务端的这次转换。
 *
 * ## 平台隔离
 *
 * 本模块的 class 在 Paper/Spigot 上**不会被加载**（装配点在 `Folia.isFolia` 为 false 时直接返回），
 * 因此其中的 Folia 类型引用不会触发 `NoClassDefFoundError`。
 */
plugins {
    kotlin("jvm")
}

dependencies {
    // 只依赖主模块的接口（Java 8 产物），不依赖其实现
    compileOnly(project(":platform:platform-bukkit"))
    // Folia 服务端内部类型：ThreadedRegionizer / TickRegions / TickData
    compileOnly("cn.allinmc:folia-server:${property("folia.server.version")}:mojang-mapped")
    // Folia 公开 API：scheduler 子包（RegionScheduler / EntityScheduler / GlobalRegionScheduler）。
    // 服务端产物含实现类但不含这套 API 的编译期签名，故两者都要。
    compileOnly("cn.allinmc:folia-api:${property("folia.api.version")}")
    // Bukkit API（World 等）：由 NMS 包提供
    compileOnly("ink.ptms.core:v12004:12004:universal")
    // taboolib 的 Folia 调度器封装（FoliaExecutor / BukkitPlugin）：与主模块同一版本来源。
    // 版本取自根 gradle.properties 的 taboolib.version——本模块不套 serverprobe.base
    // （需 Java 17 编译），无法继承约定里的 version{taboolib=...}，只能引用同一变量。
    compileOnly("io.izzel.taboolib:common-platform-api:${property("taboolib.version")}")
    compileOnly("io.izzel.taboolib:platform-bukkit:${property("taboolib.version")}")
}

// 与主模块不同：本模块用 Java 17 编译（record 需要 16+，服务端 asm-9.4 只认到 major 64）
configure<JavaPluginExtension> {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // 产出 Java 17 字节码（major 61）：在 asm-9.4 上限（major 64）之内
    sourceCompatibility = "17"
    targetCompatibility = "17"
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}
