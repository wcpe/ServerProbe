plugins {
    id("serverprobe.e2e-harness")
}

dependencies {
    // Folia 全局区域调度器的编译期签名（GlobalRegionScheduler/ScheduledTask）：
    // v12004 是纯 Spigot 口径、不含 paper 扩展 API，且 classpath 中同名类先到先得——
    // 故 paper-api 必须声明在 v12004 之前，否则其 Spigot 版 org.bukkit.Server 会遮蔽
    // paper 版的扩展方法签名。仅编译期可见，运行期由服务端提供；
    // 非 Folia 服务器走不到调用路径（JVM 延迟链接保证）。
    compileOnly("io.papermc.paper:paper-api:1.20.1-R0.1-SNAPSHOT")
    compileOnly("ink.ptms.core:v12004:12004:universal")
}

java.toolchain.languageVersion.set(JavaLanguageVersion.of(17))
// 矩阵需在 Java 8 服务器上加载；编译器用 17，字节码保持 Java 8。
tasks.withType<JavaCompile>().configureEach {
    options.release.set(8)
}

sourceSets.main {
    java.srcDir("../network-harness-common/src/main/java")
}

tasks.jar {
    archiveBaseName.set("mc-testkit-network-bukkit-harness")
}

// 服务端 API SNAPSHOT 须在 JVM 17 上解析；目标属性保持 17，仅让编译产物落到 Java 8 字节码。
configurations.compileClasspath {
    attributes {
        attribute(org.gradle.api.attributes.java.TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
    }
}
