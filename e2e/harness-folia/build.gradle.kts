/**
 * E2E harness 的 Folia 服务端内部类型访问模块（**Java 17 字节码**）。
 *
 * 与生产侧 `platform-bukkit-folia` 同理：E2E 验收需要读取「当前 region tick 线程的真实
 * region id」来与公开快照严格对应，而 `TickRegionScheduler` / `ThreadedRegion` 是
 * Folia 服务端内部类型，在 Paper/Spigot 上不存在。故独立成模块，直接 compileOnly 真实
 * `cn.allinmc:folia-server` 产物（mojang-mapped），零反射、零桩。
 *
 * 平台隔离不靠按名装配，而靠**调用点门控**：主 harness 直编译期引用本模块的访问器，
 * 但调用指令只出现在 Folia region 调度任务的执行路径上——JVM 符号引用延迟到首次执行
 * 才链接，非 Folia/旧版本服务器永远不执行这些指令，自然不会触发 NoClassDefFoundError。
 * （与本文件既有的 `server.regionScheduler` 直编先例同一原理。）
 */
plugins {
    kotlin("jvm")
}

dependencies {
    // Folia 服务端内部类型：TickRegionScheduler / ThreadedRegionizer$ThreadedRegion。
    // 运行期由服务端自身提供，仅编译期可见。
    compileOnly("cn.allinmc:folia-server:${property("folia.server.version")}:mojang-mapped")
}

// Java 17 字节码：与 platform-bukkit-folia 同口径（Folia 运行于 Java 17+；
// 非 Folia 服务器永不执行引用本模块类的指令，高版本字节码无兼容风险）。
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
    }
}
