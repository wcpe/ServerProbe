import io.izzel.taboolib.gradle.*

plugins {
    id("serverprobe.base")
}

// BungeeCord 代理端采集器模块(Java 8,无 Bukkit/NMS,保持纯净)。
taboolib {
    env {
        install(BungeeCord)
    }
}

dependencies {
    compileOnly(project(":api"))
    // IOC 注解(仅编译期);运行期由 plugin 的 autoTakeover 统一扫描纳管
    compileOnly("top.wcpe.taboolib.ioc:taboolib-ioc-annotation:${property("taboolib.ioc.version")}")
    // core:依赖 ProbeRegistry / ProbeLogger 完成服务发现自注册
    compileOnly(project(":project:core"))
    // BungeeCord 服务端 API(ProxyServer / ServerInfo 等),代理端采集 totalOnline 与各子服在线
    compileOnly("net.md-5:bungeecord-api:1.20-R0.2")
    // Netty：取证 handler 直接继承 ChannelDuplexHandler，避免逐包反射转发。
    // BungeeCord 本身由 Netty 承载，运行期必然存在；编译期绑定与 Bukkit 端同一口径。
    compileOnly("io.netty:netty-transport:4.1.82.Final")
    compileOnly("io.netty:netty-buffer:4.1.82.Final")
    compileOnly("io.netty:netty-common:4.1.82.Final")
    testImplementation("net.md-5:bungeecord-api:1.20-R0.2")
    // 检查取证监听器的实际事件类型引用。
    testImplementation("org.ow2.asm:asm-commons:9.11.1")
    // 测试需解析 LogPathProvider 父接口（日志路径适配器单测），取证服务的行为测试还要实例化
    // BungeeNettyForensicsService——其父类型与协作方都在 core/api 里，compileOnly 不进测试运行期，
    // 故测试侧显式补齐。
    testImplementation(project(":project:core"))
    testImplementation(project(":api"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    // JUnit 5.12+ 要求测试运行期显式具备 Platform launcher，否则 Gradle 报
    // "Could not start Gradle Test Executor / Failed to load JUnit Platform"。
    // 版本由 junit-jupiter 传递的 junit-bom 管理，无需在此写死。
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
