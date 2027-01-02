plugins {
    `kotlin-dsl`
}

group = "top.wcpe.mc.plugin.serverprobe.buildlogic"

val functionalTest = sourceSets.create("functionalTest")
gradlePlugin.testSourceSets(functionalTest)
val junit = "org.junit.jupiter:junit-jupiter:5.14.5"

dependencies {
    // 外部插件以 marker 坐标引入（group = 插件 id，artifact = 插件 id + ".gradle.plugin"），
    // 使 precompiled script plugins 可以在编译期引用其类型与 DSL。
    implementation("org.jetbrains.kotlin.jvm:org.jetbrains.kotlin.jvm.gradle.plugin:2.5.0")
    // 2.0.38-wcpe.3 起修复了「运行期模块（taboolib/module、taboolib/library）被整包重定位」
    // 导致动态下载的依赖永远匹配不上的问题（RelocateRemapper.skipRuntimeModulePrefixes）。
    // 未升到它之前，@Surgeon/@Lead/@Trail 会被改写到插件命名空间而运行期不存在，
    // Incision 全程静默失效（incisionEnabled 永远 false）。
    implementation("top.wcpe.taboolib:top.wcpe.taboolib.gradle.plugin:3.2.0")
    // 发行包校验直接检查最终字节码，不加载平台相关的业务类型。
    implementation("org.ow2.asm:asm:9.11.1")
    implementation("org.ow2.asm:asm-commons:9.11.1")
    // 0.2.2 将运行期索引生成任务接到 jar，运行库版本仍由根工程属性控制。
    // 注意：根 settings.gradle.kts 的 pluginManagement.plugins 只约束根构建的 plugins {}；
    // 本 included build 通过 implementation 自带 IoC 插件类路径，实际生效的版本由这一行决定。
    implementation("top.wcpe.taboolib.ioc:top.wcpe.taboolib.ioc.gradle.plugin:0.2.2")
    implementation("io.gitlab.arturbosch.detekt:io.gitlab.arturbosch.detekt.gradle.plugin:1.23.7")
    // 0.10.0 起 `ServerLauncher` 用前缀 `io.papermc.paperclip.` 识别 paperclip 入口（旧版是精确匹配
    // `...paperclip.Main`）。Paper 1.8.8–1.17.1 的主类是 `...paperclip.Paperclip`，精确匹配识别不到，
    // 会被误当成 thin jar 走 `-cp` 启动，旧版 paperclip 在 `-cp` 下拿不到 Instrumentation API，
    // 报“Unable to retrieve Instrumentation API”后退出，矩阵最老版本场景永远跑不通。
    implementation("top.wcpe.mc-testkit:top.wcpe.mc-testkit.gradle.plugin:0.23.2")

    // ProjectBuilder 直接应用约定插件，仅增量构建验收需要 TestKit 的真实任务结果。
    testImplementation(gradleTestKit())
    // 工作流按 YAML 节点验证，避免将注释或其他步骤误当作发布门禁。
    testImplementation("org.yaml:snakeyaml:2.7")
    testImplementation(junit)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    add(functionalTest.implementationConfigurationName, junit)
    add(functionalTest.runtimeOnlyConfigurationName, "org.junit.platform:junit-platform-launcher")
}

// 显式声明输入，工作流变更时会使契约测试失效，测试不再依赖启动目录。
tasks.processTestResources {
    from("../.github/workflows") {
        include("release.yml", "snapshot.yml", "e2e.yml")
        into("workflows")
    }
}

// 该夹具只应用 CI 插件。只注入它所需的本工程类与插件描述符，避免转换整套平台插件。
tasks.named<org.gradle.plugin.devel.tasks.PluginUnderTestMetadata>("pluginUnderTestMetadata") {
    pluginClasspath.setFrom(sourceSets.main.get().output)
}
val verifyIncrementalBuild = tasks.register<Test>("functionalTest") {
    group = "verification"
    description = "在独立最小项目中验证 Gradle 增量执行结果"
    testClassesDirs = functionalTest.output.classesDirs
    classpath = functionalTest.runtimeClasspath
    useJUnitPlatform()
    shouldRunAfter(tasks.test)
}
tasks.check { dependsOn(verifyIncrementalBuild) }

tasks.test {
    useJUnitPlatform()
    // ProjectBuilder 在当前测试进程内创建 Gradle 项目。
    maxHeapSize = "512m"
    testLogging {
        events("passed", "failed", "skipped")
    }
}

// build-logic 自身的编译目标：21（mc-testkit 等插件构件以 Java 21 目标发布，consumer 必须 ≥21
// 才能 variant 匹配；产物运行于 Gradle daemon 的 JDK 21，兼容）
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
