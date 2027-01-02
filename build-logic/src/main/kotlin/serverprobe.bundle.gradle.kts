/**
 * ServerProbe 主插件（plugin 模块）的打包与校验约定：
 * - 二合一 jar：agent manifest（Premain/Agent）、全部子模块输出合流、Arthas 双运行时闭包注入
 * - Java 8 Paper 验收专用瘦 Agent（mcpJava8Agent）及其结构校验
 * - 发行 Jar 的五项校验挂入 check（CI 链）：IoC 索引/Arthas 闭包/禁止内置业务集成/Velocity 描述符/SQLite 内置
 *
 * convention 应用顺序：plugins 块声明序（base 先于 bundle），脚本体直配（早于 TabooLib 的 afterEvaluate 读取 archiveBaseName）。
 */

import top.wcpe.mc.plugin.serverprobe.buildlogic.IocIndexVerifier
import top.wcpe.mc.plugin.serverprobe.buildlogic.PrepareArthasRuntime
import top.wcpe.mc.plugin.serverprobe.buildlogic.VelocityDescriptor
import java.util.jar.Manifest
import java.util.zip.ZipFile

plugins {
    java
}

val arthasLegacyVersion = providers.gradleProperty("arthasLegacyVersion").orElse("3.1.1")
    val arthasModernVersion = providers.gradleProperty("arthasModernVersion").orElse("4.3.2")
    val arthasLegacyPackaging = configurations.create("arthasLegacyPackaging") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    val arthasModernPackaging = configurations.create("arthasModernPackaging") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies {
        arthasLegacyPackaging("com.taobao.arthas:arthas-packaging:${arthasLegacyVersion.get()}:bin@zip")
        arthasModernPackaging("com.taobao.arthas:arthas-packaging:${arthasModernVersion.get()}:bin@zip")
    }
    val arthasDescriptorDirectory = layout.buildDirectory.dir("generated/arthas-runtime")

    val prepareArthasRuntime = tasks.register<PrepareArthasRuntime>("prepareArthasRuntime") {
        group = "build"
        description = "提取并校验 Java 8–16 与现代 JVM 的 Arthas 最小运行闭包"
        legacyVersion.set(arthasLegacyVersion)
        modernVersion.set(arthasModernVersion)
        legacyArchive.set(layout.file(arthasLegacyPackaging.elements.map { it.single().asFile }))
        modernArchive.set(layout.file(arthasModernPackaging.elements.map { it.single().asFile }))
        outputDirectory.set(arthasDescriptorDirectory)
    }

    // ── 二合一 jar：agent 入口 + 子模块合流 + Arthas 闭包注入 ──
    // 跨项目产物一律用 root 目录路径 + 字符串任务依赖（避免配置期递归跨项目 sourceSets 访问）。
    tasks.named<Jar>("jar") {
        archiveBaseName.set(rootProject.name)
        // 声明二合一 jar 的 agent 入口。这些属性经 TabooLib 打包(taboolibMainTask)原样保留(实测):
        // MANIFEST.MF 作为非 class 资源直接透传,不被 ASM 改写。
        manifest {
            attributes(
                "Premain-Class" to "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent",
                "Agent-Class" to "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent",
                "Can-Retransform-Classes" to "true",
                "Can-Redefine-Classes" to "true",
            )
        }
        // 将所有 project:* 子模块和 api 的编译输出打包进最终 JAR。
        // 依赖方向：显式 dependsOn 各子模块 classes（字符串路径，惰性解析）。
        val moduleClassDirs = listOf(
            ":api",
            ":project:core",
            ":platform:platform-bukkit",
            // Paper tick 静态通路（编译桩转发，Java 8 字节码）：字节码仅 invokeinterface/invokestatic，
            // 非 Paper 运行时首次调用即熔断降级，类本身可安全加载于全平台。
            ":platform:platform-bukkit-paper",
            ":platform:platform-bukkit-nms",
            // Folia region 采集与全局 tick 采样实现（Java 17 字节码）：只在 Folia 上经运行时装配加载，
            // 其余平台的类加载器不会触碰它。字节码门禁对该模块产物单独豁免。
            ":platform:platform-bukkit-folia",
            ":platform:platform-bungee",
            ":platform:platform-velocity",
        )
        dependsOn(moduleClassDirs.map { "$it:classes" })
        moduleClassDirs.forEach { path ->
            val projectDirName = path.split(":").filter(String::isNotBlank).joinToString("/")
            from(rootProject.layout.projectDirectory.dir("$projectDirName/build/classes/java/main"))
            from(rootProject.layout.projectDirectory.dir("$projectDirName/build/classes/kotlin/main"))
        }
        from(rootProject.layout.projectDirectory.dir("diagnostics/diagnostics-arthas/build/classes/kotlin/main"))
        dependsOn(":diagnostics:diagnostics-arthas:classes")
        dependsOn(prepareArthasRuntime)
        listOf(arthasLegacyVersion, arthasModernVersion).forEach { version ->
            from(arthasDescriptorDirectory.map { it.dir(version.get()) }) {
                into("META-INF/serverprobe/arthas/${version.get()}")
            }
        }
        from(arthasDescriptorDirectory.map { it.file("runtime.properties") }) {
            into("META-INF/serverprobe/arthas")
        }
    }

    // ── Java 8 Paper 验收专用的瘦 Agent ──
    //
    // 旧版 Paper 的父优先类加载会从完整 ServerProbe Agent jar 的 system ClassLoader 解析 BukkitPlugin，
    // 进而破坏插件初始化；此产物只保留 Instrumentation 数据桥所需入口，正式单 Jar 分发策略不变。
    val mcpJava8Agent = tasks.register<Jar>("mcpJava8Agent") {
        group = "verification"
        description = "构建 Java 8 Paper 验收所需的最小 Instrumentation Agent"
        archiveFileName.set("serverprobe-mcp-java8-agent.jar")
        from(project.extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class.java).getByName("main").output) {
            include("top/wcpe/mc/plugin/serverprobe/agent/ProbeAgent.class")
            include("top/wcpe/mc/plugin/serverprobe/agent/ProbeAgentBridge*.class")
            include("top/wcpe/mc/plugin/serverprobe/agent/BootstrapBridgeInstaller*.class")
        }
        manifest {
            attributes(
                "Premain-Class" to "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent",
                "Agent-Class" to "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent",
                "Can-Retransform-Classes" to "true",
                "Can-Redefine-Classes" to "true",
            )
        }
    }

    val java8Artifact = mcpJava8Agent.flatMap { it.archiveFile }
    val verifyMcpJava8Agent = tasks.register("verifyMcpJava8Agent") {
        group = "verification"
        description = "校验 Java 8 瘦 Agent 的类边界与 Agent 清单"
        val agentFile = java8Artifact
        inputs.file(agentFile)
        doLast {
            val artifact = agentFile.get().asFile
            ZipFile(artifact).use { archive ->
                val entries = buildSet {
                    val iterator = archive.entries()
                    while (iterator.hasMoreElements()) add(iterator.nextElement().name)
                }
                val required = setOf(
                    "top/wcpe/mc/plugin/serverprobe/agent/ProbeAgent.class",
                    "top/wcpe/mc/plugin/serverprobe/agent/ProbeAgentBridge.class",
                    "top/wcpe/mc/plugin/serverprobe/agent/BootstrapBridgeInstaller.class",
                    "META-INF/MANIFEST.MF",
                )
                check(entries.containsAll(required)) { "Java 8 瘦 Agent 缺少必要入口：${required - entries}" }
                check(entries.none { it == "plugin.yml" || it.startsWith("top/wcpe/mc/plugin/serverprobe/taboolib/") }) {
                    "Java 8 瘦 Agent 不得包含 Bukkit 插件实现"
                }
                check(entries.none { it.contains("StartupProfilingTransformer") || it.contains("StartupStackSampler") }) {
                    "Java 8 瘦 Agent 不得携带启动期采集实现"
                }
                val manifest = archive.getInputStream(archive.getEntry("META-INF/MANIFEST.MF")).use { input ->
                    Manifest(input).mainAttributes
                }
                check(manifest.getValue("Premain-Class") == "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent") {
                    "Java 8 瘦 Agent 缺少 Premain-Class"
                }
                check(manifest.getValue("Agent-Class") == "top.wcpe.mc.plugin.serverprobe.agent.ProbeAgent") {
                    "Java 8 瘦 Agent 缺少 Agent-Class"
                }
                check(manifest.getValue("Can-Retransform-Classes") == "true" && manifest.getValue("Can-Redefine-Classes") == "true") {
                    "Java 8 瘦 Agent 未声明类重转换与重定义能力"
                }
            }
        }
    }

    // ── 发行 Jar 五项校验（挂 check，CI 链） ──

    val bundledArtifacts = files(
        tasks.named<Jar>("jar").flatMap { it.archiveFile },
        tasks.named<Zip>("taboolibEmbeddedJar").flatMap { it.archiveFile },
    )
    val providerRuntime = configurations.create("probeProviderRuntime") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }
    dependencies {
        providerRuntime("top.wcpe.taboolib:common:${providers.gradleProperty("taboolib.version").get()}")
        providerRuntime("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
        providerRuntime("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.1")
    }
    val verifyIocIndex = tasks.register("verifyIocIndex") {
        group = "verification"
        description = "验证最终发行 Jar 的 IoC 索引、组件和注入元数据"
        // TabooLib 最后会原位重写 jar。只验最终成品，不能把子模块的同名资源当作主索引。
        dependsOn("taboolibMainTask")
        val generated = tasks.named<top.wcpe.taboolib.ioc.gradle.analysis.AnalyzeTaboolibIocBeansTask>(
            "analyzeTaboolibIocBeans",
        ).flatMap { it.indexFile }
        val shared = tasks.named<Jar>("jar").flatMap { it.archiveFile }
        val variants = bundledArtifacts
        val sharedRuntime = files(providerRuntime)
        inputs.files(variants, generated, sharedRuntime)
        doLast {
            for (artifact in variants) {
                val runtime = if (artifact == shared.get().asFile) sharedRuntime.files else emptySet()
                val count = IocIndexVerifier.verify(artifact, generated.get().asFile, runtime)
                logger.lifecycle("${artifact.name} 的 IoC 索引通过校验，共 $count 个组件")
            }
        }
    }

    val verifyArthasRuntimeClosure = tasks.register("verifyArthasRuntimeClosure") {
        group = "verification"
        description = "校验发行 Jar 仅包含经许可的 Arthas 双运行时最小闭包"
        val legacy = arthasLegacyVersion.get()
        val modern = arthasModernVersion.get()
        inputs.property("legacy", legacy)
        inputs.property("modern", modern)
        val variants = bundledArtifacts
        inputs.files(variants)
        doLast {
            for (artifact in variants) {
                ZipFile(artifact).use { archive ->
                    val iterator = archive.entries()
                    val entries = buildSet {
                        while (iterator.hasMoreElements()) add(iterator.nextElement().name)
                    }
                    val prefixes = setOf(legacy, modern)
                        .map { version -> "META-INF/serverprobe/arthas/$version/" }
                    val required = prefixes.flatMap { prefix ->
                        listOf(
                            "${prefix}arthas-core.jar",
                            "${prefix}arthas-boot.jar",
                            "${prefix}arthas-agent.jar",
                            "${prefix}arthas-spy.jar",
                            "${prefix}LICENSE",
                            "${prefix}NOTICE",
                            "${prefix}sha256.properties",
                        )
                    }.toSet() + "META-INF/serverprobe/arthas/runtime.properties"
                    check(entries.containsAll(required)) { "发行 Jar 缺少 Arthas 运行闭包：${required - entries}" }
                    // 现代闭包必须带 vmtool 的 JNI 库（在 lib/ 子目录）——缺它 vmtool 恒报
                    // "no ArthasJniLibrary in java.library.path"，而运行期不会联网补下载。
                    val modernPrefix = "META-INF/serverprobe/arthas/${modern}/"
                    check("${modernPrefix}lib/libArthasJniLibrary-x64.so" in entries) {
                        "发行 Jar 缺少 vmtool JNI 库：${modernPrefix}lib/libArthasJniLibrary-x64.so"
                    }
                    // async-profiler 原生库：仅现代闭包（4.x）应含 Linux x64 库
                    check(entries.contains("${modernPrefix}libasyncProfiler-linux-x64.so")) {
                        "发行 Jar 现代 Arthas 闭包缺少 libasyncProfiler-linux-x64.so"
                    }
                    val forbidden = entries.filter { entry ->
                        prefixes.any(entry::startsWith) && (
                            entry.contains("arthas-client", ignoreCase = true) ||
                                entry.contains("arthas-demo", ignoreCase = true) ||
                                entry.contains("math-game", ignoreCase = true) ||
                                entry.endsWith(".bat") || entry.endsWith(".sh") ||
                                entry.contains("/mcp/", ignoreCase = true)
                            )
                    }
                    check(forbidden.isEmpty()) { "发行 Jar 包含被禁止的 Arthas 上游组件：${forbidden.joinToString()}" }
                }
            }
        }
    }

    val verifyNoBuiltInBusinessIntegration = tasks.register("verifyNoBuiltInBusinessIntegration") {
        group = "verification"
        description = "校验发行 Jar 不含内置业务集成实现，且未打包外部业务 API"
        val variants = bundledArtifacts
        inputs.files(variants)
        doLast {
            for (artifact in variants) {
                val entries = ZipFile(artifact).use { archive ->
                    buildSet {
                        val iterator = archive.entries()
                        while (iterator.hasMoreElements()) add(iterator.nextElement().name)
                    }
                }
                // 内置业务集成已随移除：发行 Jar 中不得再现其包路径，也不得保留旧 Bukkit 业务实现。
                val builtIn = entries.filter {
                    it.startsWith("top/wcpe/mc/plugin/serverprobe/integration/") ||
                        it.startsWith("top/wcpe/mc/plugin/serverprobe/bukkit/business/")
                }
                check(builtIn.isEmpty()) { "发行 Jar 不得包含内置业务集成实现：${builtIn.joinToString()}" }
                val forbidden = entries.filter {
                    it.startsWith("top/wcpe/mc/plugin/multicurrencyeconomy/") ||
                        it.startsWith("top/wcpe/mc/plugin/allininventorysync/")
                }
                check(forbidden.isEmpty()) { "发行 Jar 不得打包外部业务 API：${forbidden.joinToString()}" }
            }
        }
    }

    val verifyVelocityDescriptorDependencies = tasks.register("verifyVelocityDescriptorDependencies") {
        group = "verification"
        description = "校验 Velocity 描述符不声明 Bukkit 专属业务插件依赖"
        val variants = bundledArtifacts
        inputs.files(variants)
        doLast {
            for (artifact in variants) {
                ZipFile(artifact).use { archive ->
                    val entry = archive.getEntry("velocity-plugin.json") ?: error("发行 Jar 缺少 velocity-plugin.json")
                    archive.getInputStream(entry).bufferedReader().use(VelocityDescriptor::verify)
                }
            }
        }
    }

    val verifySqliteJdbcPackaging = tasks.register("verifySqliteJdbcPackaging") {
        group = "verification"
        description = "校验发行 Jar 内置 SQLite JDBC 驱动及其原生库，避免运行期联网下载"
        val variants = bundledArtifacts
        inputs.files(variants)
        doLast {
            for (artifact in variants) {
                val entries = ZipFile(artifact).use { archive ->
                    buildSet {
                        val iterator = archive.entries()
                        while (iterator.hasMoreElements()) add(iterator.nextElement().name)
                    }
                }
                check("org/sqlite/JDBC.class" in entries) { "发行 Jar 缺少 SQLite JDBC 驱动" }
                check(entries.any { it.startsWith("org/sqlite/native/") }) { "发行 Jar 缺少 SQLite 原生库" }
            }
        }
    }

    tasks.named("check") {
        dependsOn(verifyIocIndex)
        dependsOn(verifyNoBuiltInBusinessIntegration)
        dependsOn(verifyArthasRuntimeClosure)
        dependsOn(verifySqliteJdbcPackaging)
        dependsOn(verifyVelocityDescriptorDependencies)
}
