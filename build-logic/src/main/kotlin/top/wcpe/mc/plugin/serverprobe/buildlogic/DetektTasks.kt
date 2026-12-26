package top.wcpe.mc.plugin.serverprobe.buildlogic

import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.DetektCreateBaselineTask
import io.gitlab.arturbosch.detekt.DetektGenerateConfigTask
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.Project
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register

/**
 * Detekt 1.x 的插件入口依赖 Gradle 已弃用的 ReportingExtension.file 和 setVisible。
 * 直接注册同版本的官方任务，保留现有规则、模块基线、分源集检查及五种报告。
 */
fun Project.registerDetekt(target: String) {
    val rules = rootProject.layout.projectDirectory.file("config/detekt/detekt.yml")
    val defaultBaseline = layout.projectDirectory.file("detekt-baseline.xml")
    val settings = extensions.create<DetektExtension>("detekt").apply {
        config.setFrom(rules)
        baseline = defaultBaseline.asFile
        buildUponDefaultConfig = true
        parallel = true
    }
    val cli = configurations.create("detekt") {
        isCanBeConsumed = false
        defaultDependencies {
            add(project.dependencies.create("io.gitlab.arturbosch.detekt:detekt-cli:${settings.toolVersion}"))
        }
    }
    val plugins = configurations.create("detektPlugins") { isCanBeConsumed = false }
    val sources = extensions.getByType<SourceSetContainer>()

    fun registerChecks(suffix: String, source: Any) {
        val sourceSet = if (suffix.isEmpty()) null else sources.named(suffix.replaceFirstChar { it.lowercase() })
        val specific = layout.projectDirectory.file("detekt-${suffix.lowercase()}.xml")
        val baselineFile = if (sourceSet != null && specific.asFile.isFile) specific else defaultBaseline
        val reportDir = layout.buildDirectory.dir("reports/detekt")
        tasks.register<Detekt>("detekt$suffix") {
            group = "verification"
            description = "使用模块规则与基线检查 Kotlin 源码"
            setSource(source)
            include("**/*.kt", "**/*.kts")
            detektClasspath.setFrom(cli)
            pluginClasspath.setFrom(plugins)
            config.setFrom(settings.config)
            if (baselineFile.asFile.isFile) baseline.set(baselineFile)
            sourceSet?.let { classpath.from(it.map { set -> set.compileClasspath + set.output }) }
            jvmTarget = target
            buildUponDefaultConfig = settings.buildUponDefaultConfig
            parallel = settings.parallel
            ignoreFailures = settings.isIgnoreFailures
            allRules = settings.allRules
            autoCorrect = settings.autoCorrect
            disableDefaultRuleSets = settings.disableDefaultRuleSets
            debug = settings.debug
            reportsDir.set(reportDir.map { it.asFile })
            reports {
                val formats = mapOf("xml" to xml, "html" to html, "txt" to txt, "sarif" to sarif, "md" to md)
                formats.forEach { (extension, report) ->
                    report.required.set(true)
                    report.outputLocation.set(reportDir.map { it.file("detekt$suffix.$extension") })
                }
            }
        }
        tasks.register<DetektCreateBaselineTask>("detektBaseline$suffix") {
            group = "verification"
            description = "按当前模块的规则生成 Detekt 基线"
            setSource(source)
            include("**/*.kt", "**/*.kts")
            detektClasspath.setFrom(cli)
            pluginClasspath.setFrom(plugins)
            config.setFrom(settings.config)
            baseline.set(if (sourceSet == null) defaultBaseline else specific)
            sourceSet?.let { classpath.from(it.map { set -> set.compileClasspath + set.output }) }
            jvmTarget = target
            buildUponDefaultConfig.set(settings.buildUponDefaultConfig)
            parallel.set(settings.parallel)
            ignoreFailures.set(settings.isIgnoreFailures)
            allRules.set(settings.allRules)
            autoCorrect.set(settings.autoCorrect)
            disableDefaultRuleSets.set(settings.disableDefaultRuleSets)
            debug.set(settings.debug)
        }
    }
    registerChecks("", settings.source)
    registerChecks("Main", files("src/main/java", "src/main/kotlin"))
    registerChecks("Test", files("src/test/java", "src/test/kotlin"))
    tasks.register<DetektGenerateConfigTask>("detektGenerateConfig") {
        detektClasspath.setFrom(cli)
        pluginClasspath.setFrom(plugins)
        group = "verification"
        configFile.set(rules)
    }
    tasks.named("check") { dependsOn("detekt") }
}
