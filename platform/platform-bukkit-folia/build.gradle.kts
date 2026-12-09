/**
 * Folia region 采集与线程调度实现（**Java 8 字节码**）。
 *
 * ## 为什么单独成模块
 *
 * 本模块引用 Folia 服务端内部类型（`ThreadedRegionizer` / `TickRegions` / `TickData` /
 * `TickRegionScheduler`），它们在 Paper/Spigot 上不存在，链接即失败。故与主模块隔离：
 * 主模块只持有 Java 8 可见的接口，运行时按 `Folia.isFolia` 装配本模块的实现类。
 *
 * ## 为什么用编译期桩而不是直接依赖服务端 jar
 *
 * Folia 的 `TickData.TickReportData` 等是 **record**（Java 16+），其父类 `java.lang.Record`
 * 在 Java 8 不存在，Java 8 编译器**直接拒绝**引用：
 *
 * ```
 * Cannot access 'java.lang.Record' which is a supertype of 'TickData.TickReportData'
 * ```
 *
 * 解决办法是 `src/stub/java` 下的**编译期桩**：同名同签名的普通类（非 record），
 * 只镜像被引用到的成员。Java 8 字节码里对这些成员的调用只记录「类名+方法名+描述符」，
 * 运行期由 Folia 真类按同样签名解析——record 的访问器是实例方法，与普通类方法在
 * invokevirtual 上完全等价。
 *
 * **桩源码只参与编译，绝不打包**：`sourceSets` 里声明为独立 source set 且不加入
 * jar 的 from；打包清单由 `serverprobe.bundle` 按 `build/classes/{java,kotlin}/main` 收集，
 * 本模块的 stub 输出目录不在其中。
 *
 * ## 为什么不再依赖 cn.allinmc:folia-server
 *
 * 依赖服务端产物会引入 record 类型，回到上面的编译期死路。改用桩后只需 `folia-api`
 * （提供 `org.bukkit.*` 与 scheduler 子包）。
 *
 * ## 平台隔离
 *
 * 本模块的 class 在 Paper/Spigot 上**不会被加载**（装配点在 `Folia.isFolia` 为 false 时
 * 直接返回），因此其中的 Folia 类型引用不会触发 `NoClassDefFoundError`。
 */
plugins {
    kotlin("jvm")
}

/** 桩源码目录：仅编译期可见，不打包、不发布。 */
val stub: SourceSet = sourceSets.create("stub") {
    java.srcDir("src/stub/java")
}

dependencies {
    // 只依赖主模块的接口（Java 8 产物），不依赖其实现
    compileOnly(project(":platform:platform-bukkit"))
    // Bukkit API（World / Location / Bukkit）：与主模块同一来源。
    // 不再需要 folia-api——scheduler 子包已由 taboolib 的 FoliaExecutor 间接使用，
    // 内部实现类由 src/stub/java 的编译期桩提供。
    compileOnly("ink.ptms.core:v12004:12004:universal")
    // taboolib 的 Folia 调度器封装（FoliaExecutor / BukkitPlugin）：与主模块同一版本来源。
    // 版本取自根 gradle.properties 的 taboolib.version——本模块不套 serverprobe.base，
    // 无法继承约定里的 version{taboolib=...}，只能引用同一变量。
    compileOnly("io.izzel.taboolib:common-platform-api:${property("taboolib.version")}")
    compileOnly("io.izzel.taboolib:platform-bukkit:${property("taboolib.version")}")
    // 主源码编译期可见桩；桩本身不进任何产物
    compileOnly(stub.output)
    // 桩自身也要编译：RegionScheduler 桩引用 org.bukkit.*
    "stubCompileOnly"("ink.ptms.core:v12004:12004:universal")
}

// 与主模块一致：Java 8 字节码（发行物要能放进 Java 8 服务器而不被扫描器拒绝）
configure<JavaPluginExtension> {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(8))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    sourceCompatibility = "1.8"
    targetCompatibility = "1.8"
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}
