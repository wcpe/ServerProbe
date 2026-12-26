import top.wcpe.mc.plugin.serverprobe.buildlogic.GitVersionSource
import top.wcpe.mc.plugin.serverprobe.buildlogic.VersionResolver

val explicitVersion = providers.gradleProperty("version").orNull
val resolvedVersion = if (explicitVersion.isNullOrBlank()) {
    val rootDirectory = rootProject.layout.projectDirectory
    providers.of(GitVersionSource::class) {
        parameters.workingDirectory.set(rootDirectory)
    }.get()
} else {
    VersionResolver.fromInputs(explicitVersion, null, null)
}

allprojects {
    version = resolvedVersion.version
}

tasks.register("printVersion") {
    group = "help"
    description = "只读打印当前构建版本及其来源"
    doLast {
        logger.lifecycle("version=${resolvedVersion.version}")
        logger.lifecycle("source=${resolvedVersion.source}")
        logger.lifecycle("tag=${resolvedVersion.tag ?: "none"}")
        logger.lifecycle("commit=${resolvedVersion.commit ?: "none"}")
    }
}
