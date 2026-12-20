import top.wcpe.mc.plugin.serverprobe.buildlogic.VersionResolver

val explicitVersion = providers.gradleProperty("version").orNull
val resolvedVersion = VersionResolver.resolve(rootProject.projectDir, explicitVersion)

allprojects {
    version = resolvedVersion.version
}

val printVersion by tasks.registering {
    group = "help"
    description = "只读打印当前构建版本及其来源"
    doLast {
        logger.lifecycle("version=${resolvedVersion.version}")
        logger.lifecycle("source=${resolvedVersion.source}")
        logger.lifecycle("tag=${resolvedVersion.tag ?: "none"}")
        logger.lifecycle("commit=${resolvedVersion.commit ?: "none"}")
    }
}
