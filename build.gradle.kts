import top.wcpe.mc.testkit.contract.McTestkitTaskNames
import top.wcpe.mc.testkit.dsl.McTestkitExtension

plugins {
    java
    id("serverprobe.version")
    // convention 插件由 build-logic included build 供给（java/kotlin/taboolib/ioc/detekt 版本随其 implementation 固定）
    id("serverprobe.base") apply false
    id("serverprobe.e2e-harness") apply false
    id("serverprobe.bundle") apply false
    // e2e 编排：应用 top.wcpe.mc-testkit 并声明全部 mcTestkit{} 拓扑 + 场景配置注入任务（见 build-logic）
    id("serverprobe.e2e-verification")
    // CI 辅助任务：字节码门禁 / 依赖清单转换 / 覆盖率汇总 / E2E 结果断言（替代原脚本工具）
    id("serverprobe.ci-verification")
}

// 场景在配置末尾注册。在实际根工程上核对任务容器，无需从测试再启动本工程。
val verifyBuildTopology = tasks.register("verifyBuildTopology") {
    group = "verification"
    description = "核对直连、机器人、代理、集群场景及 CI 任务的实际注册结果"
}
afterEvaluate {
    val scenarios = extensions.getByType<McTestkitExtension>().declaredScenarios
    val verificationTasks = buildSet {
        for (scenario in scenarios) {
            val name = scenario.name
            val proxy = scenario.via
            if (scenario.backend == null) {
                add(McTestkitTaskNames.cluster(name))
                continue
            }
            add(McTestkitTaskNames.verify(name))
            when {
                proxy != null -> add(McTestkitTaskNames.verifyVia(name, proxy))
                scenario.botSpecs.isNotEmpty() -> add(McTestkitTaskNames.withBot(name))
            }
        }
    }
    // 合并调用时先生成本轮结果再汇总。独立执行汇总时仍不启动任何服务端。
    tasks.named("verifyE2eResults") { mustRunAfter(verificationTasks) }
    val ciTasks = setOf("verifyBytecodeGate", "generateOsvScanInput", "coverageSummary", "verifyE2eResults")
    val missing = (verificationTasks + ciTasks) - tasks.names
    verifyBuildTopology.configure {
        doLast { check(missing.isEmpty()) { "缺少已声明的场景或 CI 任务 $missing" } }
    }
}

tasks.named("check") {
    dependsOn(verifyBuildTopology)
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
    dependsOn(gradle.includedBuild("build-logic").task(":functionalTest"))
}
