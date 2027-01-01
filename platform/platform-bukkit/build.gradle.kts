import io.izzel.taboolib.gradle.*

plugins {
    id("serverprobe.base")
}

// Bukkit/Paper/Folia 平台采集器模块(Java 8)。Bukkit 专属 env 与 NMS 仅在此模块声明,实现平台隔离。
taboolib {
    env {
        install(Bukkit)
        install(I18n)
        install(Incision)
    }
}

dependencies {
    compileOnly(project(":api"))
    // IOC 注解(仅编译期);运行期由 plugin 的 autoTakeover 统一扫描纳管
    compileOnly("top.wcpe.taboolib.ioc:taboolib-ioc-annotation:${property("taboolib.ioc.version")}")
    // 启动画像兜底装配需容错读取 IOC 容器(BeanContainer);仅编译期,运行期由 plugin 合并后的重定位容器提供。
    compileOnly("top.wcpe.taboolib.ioc:taboolib-ioc:${property("taboolib.ioc.version")}")
    // core:依赖 ProbeRegistry / ProbeLogger 完成服务发现自注册
    compileOnly(project(":project:core"))
    // NMS / Bukkit API:用于 P5 ServerTickSampler 的 nmsProxy 读取 recentTps、以及世界/实体采集
    // Paper tick 静态通路（编译桩模块）：compileOnly 引用其静态入口，
    // 字节码由 bundle 打入最终 jar，运行期必然在场。
    compileOnly(project(":platform:platform-bukkit-paper"))
    compileOnly(project(":platform:platform-bukkit-nms"))
    compileOnly("ink.ptms.core:v12004:12004:mapped")
    compileOnly("ink.ptms.core:v12004:12004:universal")
    // SnakeYAML：serverops 配置编辑的标准 YAML 库；运行期由服务端自带提供，编译期显式可见。
    compileOnly("org.yaml:snakeyaml:2.7")
    // Netty：取证 handler 直接继承 ChannelDuplexHandler，避免逐包反射转发。
    // 仅编译期可见，运行期由服务端自带（Paper 1.20.1 为 4.1.82）。
    // 选 4.1.82 是因为 ChannelDuplexHandler / ChannelHandlerContext / ByteBuf 的
    // 这几个签名自 Netty 4.0 起未变，编译期绑定后可在 4.1/4.2 全系运行。
    compileOnly("io.netty:netty-transport:4.2.22.Final")
    compileOnly("io.netty:netty-buffer:4.1.82.Final")
    compileOnly("io.netty:netty-common:4.1.82.Final")
    // Folia region 采集:本模块**不**依赖 Folia 服务端产物,只持有 FoliaRegionReader 接口
    // (Java 8 可见)。真正的实现与 folia-server 依赖都在独立子模块
    // platform:platform-bukkit-folia(Java 17 编译,只在 Folia 上经运行时装配加载)。
    // 这样本模块的字节码保持 Java 8,旧版服务器解析类时不会遇到 Folia 类型。
    // MsptHistogram 等纯逻辑单测(不依赖 Bukkit/NMS)
    testImplementation(project(":api"))
    // 扫描主模块的真实 JVM 类型引用，避免为验证兼容性而加载所有平台类。
    testImplementation("org.ow2.asm:asm-commons:9.11.1")
    // 取证读取器单测直接验证服务端同版本的缓冲区读指针、引用计数与分块复用。
    testImplementation("io.netty:netty-buffer:4.1.82.Final")
    testImplementation("io.netty:netty-transport:4.2.22.Final")
    // 平台事件监听的测试要构造真实 Bukkit 事件对象交给监听器（不用反射碰私有字段）。
    testImplementation("ink.ptms.core:v12004:12004:universal")
    // universal 里的 org.bukkit 类在初始化时依赖 guava（NamespacedKey/Preconditions），
    // compileOnly 不进测试运行期，因此测试侧显式补齐。
    testImplementation("com.google.guava:guava:33.8.0-jre")
    // 服务端运行期自带 SnakeYAML；单测 JVM 需要显式补齐才能用 Bukkit 同族解析器校验候选 YAML。
    testImplementation("org.yaml:snakeyaml:2.7")
    // serverops JSON 写出依赖 core 的 Gson 路径，测试运行期同样需要。
    testImplementation("com.google.code.gson:gson:2.15.0")
    // Folia region 与 Incision 单测直接使用 core 的纯逻辑辅助类。
    testImplementation(project(":project:core"))
    // 实际发行包包含访问桥。测试也要加载同一实现以覆盖缺少 Paper 重载时的回退。
    testRuntimeOnly(project(":platform:platform-bukkit-paper"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    // JUnit 5.12+ 要求测试运行期显式具备 Platform launcher，否则 Gradle 报
    // "Could not start Gradle Test Executor / Failed to load JUnit Platform"。
    // 版本由 junit-jupiter 传递的 junit-bom 管理，无需在此写死。
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // 测试跑在 JDK 21 上（发行物本身仍是 Java 8 字节码，由 bytecode-gate 钉住）。
    // 原因：平台事件监听的测试要构造真实的 Bukkit 事件对象（PlayerJoinEvent 等）——
    //
    // 这是验证“事件里的那个玩家真的被交给取证生命周期”的唯一途径，无需反射摸私有字段。
    // 而 JDK 8 的 `Proxy.newProxyInstance` 会**强制初始化**被代理的接口，
    // 一初始化 `org.bukkit.entity.Player` 就会跑到 `Bukkit.Registry` 的静态块，
    // 那里需要真实的服务器实例（无服务器时 `Bukkit.getRegistry` 抛 NPE）；
    // JDK 9+ 不再初始化接口，代理才能作为纯数据载体使用。
    javaLauncher.set(
        javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        },
    )
}
