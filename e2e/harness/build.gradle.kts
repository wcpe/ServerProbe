// ServerProbe 的 mc-testkit E2E harness；Paper API 仅在真实服务端提供。
// build script 里的 `java` 会解析成 Java 扩展，故 ZipFile 必须走顶部 import 而非全限定名。
import java.util.zip.ZipFile

plugins {
    id("serverprobe.e2e-harness")
    id("org.jetbrains.kotlin.jvm")
}

dependencies {
    // 运行期由真实 Paper 服务端提供，禁止打入插件 jar。
    compileOnly("io.papermc.paper:paper-api:1.20.1-R0.1-SNAPSHOT")
    // 被测插件的对外契约：**必须 compileOnly**。
    // 若用 implementation，下面的 jar 任务会把它打进 harness jar，于是 harness 拥有自己的一份
    // ServerProbeAPI（静态字段 services 与探针那份不是同一实例）→ 注册永不生效且不报错。
    compileOnly(project(":api"))
    // 仅编译期链接被测插件公开 API；运行期由同一测试服内的 ServerProbe 提供。
    implementation(kotlin("stdlib"))
    // 夹具核心（WS 服务端 / 断言 / 结果文件）：平台无关，随 harness jar 一起打进去。
    implementation(project(":e2e:fixture-core"))
    // 字节码回归消费者必须直接以发行 Jar 为唯一契约编译，不能退回工程源码或 API 子项目。
    testCompileOnly(files("../../plugin/build/libs/${rootProject.name}-${rootProject.version}-shared.jar"))
    // Folia 内部 region id 直编访问器（Java 17）：类打进同一 harness jar，
    // 调用指令只在 Folia region 任务线程执行（JVM 延迟链接保证非 Folia 不触碰）。
    implementation(project(":e2e:harness-folia"))
    testImplementation(kotlin("test"))
}

java {
    // 与 Kotlin 的 jvmTarget 1.8 对齐，避免 compileJava/compileKotlin 目标不一致。
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

// paper-api 1.20.1 须在 JVM 17 上解析；harness-folia 也是 Java 17 产物（调用点由 Folia
// 平台门保护）。目标属性统一放宽到 17，仅让编译产物落到 Java 8 字节码；kotlin-stdlib
// 等其余依赖本就同时满足 8/17，不受该属性影响。
configurations.configureEach {
    if (name.endsWith("Classpath")) {
        attributes {
            attribute(org.gradle.api.attributes.java.TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
        }
    }
}

kotlin {
    // 编译器可用新版 JDK，但矩阵需在 Java 8 服务器（1.8.8/1.12.2/1.16.5）上加载，必须产出 Java 8 字节码。
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

tasks.jar {
    archiveBaseName.set("mc-testkit-e2e-harness")
    // harness 自带 Kotlin 标准库；Paper API 与 ServerProbe 契约（:api）保持 compileOnly。
    duplicatesStrategy = org.gradle.api.file.DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
}

// 防回归：harness jar 内**不得**含 ServerProbe 的 api 类。
// 一旦有人把 :api 误改为 implementation，上面的 from(runtimeClasspath) 会把它打进来，
// 于是 harness 持有独立的一份 ServerProbeAPI，静态字段与探针那份分裂 → 注册静默失效。
// 注意：此处不能用全限定 java.util.zip.ZipFile——build script 里的 `java` 会解析成 Java 扩展。
val verifyNoProbeApiInHarness = tasks.register("verifyNoProbeApiInHarness") {
    description = "校验 harness jar 未打包 ServerProbe 对外契约（否则门面静态状态会分裂）"
    group = "verification"
    val jarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    inputs.file(jarFile)
    doLast {
        val artifact = jarFile.get().asFile
        val forbidden = ZipFile(artifact).use { archive ->
            archive.entries().asSequence().map { entry -> entry.name }
                .filter { name -> name.startsWith("top/wcpe/mc/plugin/serverprobe/api/") }
                .toList()
        }
        check(forbidden.isEmpty()) {
            "harness jar 不得包含 ServerProbe 契约类（:api 必须 compileOnly）：${forbidden.take(5)}"
        }
    }
}

tasks.named("check") { dependsOn(verifyNoProbeApiInHarness) }

// 防回归：第三方 Kotlin 消费者编译发行 Jar 后，安装调用必须保持静态指令。
val verifyStorageSpiConsumerBytecode = tasks.register("verifyStorageSpiConsumerBytecode") {
    description = "校验第三方 Kotlin 消费者对存储门面的调用指令"
    group = "verification"
    val testClasses = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin")
        .flatMap { it.destinationDirectory }
    inputs.dir(testClasses)
    val factory = providers
    doLast {
        val classesDirectory = testClasses.get().asFile
        val consumerClass = "top.wcpe.mc.plugin.serverprobe.e2e.StorageSpiConsumer"
        val bytecode = factory.exec {
            commandLine("javap", "-classpath", classesDirectory.absolutePath, "-p", "-c", consumerClass)
        }.standardOutput.asText.get()
        val staticCall = Regex(
            """(?m)^\s*\d+:\s+invokestatic\s+#\d+\s+// Method top/wcpe/mc/plugin/serverprobe/ServerProbeStorageApi\.install:""",
        )
        val instanceCall = Regex(
            """(?m)^\s*\d+:\s+invokevirtual\s+#\d+\s+// Method top/wcpe/mc/plugin/serverprobe/ServerProbeStorageApi\.install:""",
        )
        check(staticCall.containsMatchIn(bytecode)) {
            "第三方 Kotlin 消费者未生成 ServerProbeStorageApi.install 的 invokestatic 指令：\n$bytecode"
        }
        check(!instanceCall.containsMatchIn(bytecode)) {
            "第三方 Kotlin 消费者仍生成 ServerProbeStorageApi.install 的 invokevirtual 指令：\n$bytecode"
        }
    }
}

tasks.named("check") { dependsOn(verifyStorageSpiConsumerBytecode) }
