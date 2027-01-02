import io.izzel.taboolib.gradle.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.jar.Manifest
import java.util.zip.ZipFile

plugins {
    id("serverprobe.base")
    id("serverprobe.bundle")
}

taboolib {
    role = ProjectRole.PLUGIN
    packaging(PackagingMode.SHARED, PackagingMode.EMBEDDED)
    artifacts {
        shared { classifier = "shared" }
        embedded { classifier = "embedded" }
    }
    version {
        // 共享包从 Provider 获取 Kotlin；独立包离线携带两套运行库。
        skipKotlin = true
    }
    description {
        name(rootProject.name)
        desc("服务器探针")
        contributors {
            name("WCPE")
        }
    }
    // 将随 agent 打进二合一 jar 的 ASM 重定向到 agent 专属影子包，避免与服务器/其它插件自带的 ASM 冲突。
    // TabooLib 打包阶段（taboolibMainTask）会用 ASM ClassRemapper 按此前缀改写全部 .class：
    // 既改写 ASM 自身的包名，也同步改写 agent 类对 ASM 的全部引用，二者保持一致。
    relocate("org.objectweb.asm", "top.wcpe.mc.plugin.serverprobe.agent.shadow.asm")
    // SnakeYAML 重定向到影子包：Spigot 1.8 服务端自带 1.x（无 LoaderOptions），
    // 重定位后发行 jar 内嵌 2.x 且与服务端自带版本互不影响，全版本行为一致。
    relocate("org.yaml.snakeyaml", "top.wcpe.mc.plugin.serverprobe.agent.shadow.snakeyaml")
    // 这里**不再** exclude IoC 的 ComponentVisitor / 也不自带扫描器。
    //
    // 历史：单 jar 多平台下，官方 ComponentVisitor 把全部候选类逐个交给 ClassScanner.scan()，
    // 而 ClassScanner 内部 `clazz.declaredMethods` / `declaredFields` 会强制解析方法签名里的
    // 全部类型引用；Bukkit 端 classpath 没有 net.md_5.bungee.api.CommandSender，于是抛
    // NoClassDefFoundError，从 LOAD 阶段冒泡、中断整条注入链（真机 64 个组件全未注册，插件自我禁用）。
    //
    // 项目内曾用自定义扫描器绕过，但那是消费侧止血。该缺陷已在 taboolib-ioc 1.3.1 根治：
    //   ① ClassScanner / ConfigurationScanner 的裸反射全部收敛到 ReflectionAccess，
    //      只吞类型解析类 Error，单类失败不再拖垮整条链；
    //   ② @PlatformSide 判定前移到 scan 之前（PlatformGate）。
    // 因此恢复使用官方实现——自有实现会重复框架职责，且与框架后续修复脱节。
    env {
        install(Basic)
        install(Bukkit)
        install(CommandHelper)
        install(I18n)
        install(Incision)
        repoTabooLib = "https://maven.wcpe.top/repository/maven-public/"
        // 代理端平台,生成 bungee.yml 描述符,实现单 jar 多端
        install(BungeeCord)
        // Velocity 平台，生成 velocity-plugin.json 描述符并打包对应运行时实现。
        install(Velocity)
    }

}
taboolibIoc {
    // 是否启用自动接管：自动注入 IoC 依赖并自动追加 relocate 规则。
    autoTakeover(true)
    iocVersion(providers.gradleProperty("taboolib.ioc.version").get())
    // 静态诊断发现 error 时直接拦截构建。
    analysisFailOnError(true)
}

dependencies {
    // 壳模块需触碰 Bukkit API(主类/事件),引入 universal
    compileOnly("ink.ptms.core:v12004:12004:universal")
    taboo(project(":api"))
    taboo(project(":project:core"))
    taboo(project(":platform:platform-bukkit"))
    taboo(project(":platform:platform-bungee"))
    taboo(project(":platform:platform-velocity"))
    taboo(project(":diagnostics:diagnostics-arthas"))
    // SQLite 驱动随发行 Jar 内置，禁止运行期联网下载。
    taboo("org.xerial:sqlite-jdbc:${property("sqlite.jdbc.version")}")
    // Gson 随发行 Jar 内置：core 的 JSON 编码走标准三方库，
    // 不依赖各平台是否恰好暴露 gson（Velocity 等不保证），也禁止运行期联网下载。
    taboo("com.google.code.gson:gson:2.15.0")
    // SnakeYAML 随发行 Jar 内置并重定位：Spigot 1.8 服务端自带 1.x 没有 LoaderOptions，
    // serverops 的 YAML 编辑用 2.x API；内嵌后全版本行为一致，禁止运行期联网下载。
    taboo("org.yaml:snakeyaml:2.7")
    // 启动期 agent 的字节码插桩依赖 ASM。用 taboo(...) 而非 compileOnly:
    // taboo 既加入编译类路径(agent 纯 Java 需编译期可见 ASM),又把 ASM 的 class 实打实合并进二合一 jar,
    // 随后由上方 relocate 规则改写到 agent 影子包,确保 system ClassLoader 能加载到 relocate 后的 ASM。
    // 只在独立包中展开运行库。避免共享包混入另一份 kotlin.Metadata 或协程实现。
    listOf(
        "org.jetbrains.kotlin:kotlin-stdlib:2.3.21",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:${providers.gradleProperty("taboolibCoroutines").get()}",
    ).forEach { runtime ->
        compileOnly(runtime) { isTransitive = false }
        add("taboolibEmbeddedModules", runtime) { isTransitive = false }
    }
    taboo("org.jetbrains:annotations:26.1.0")
    taboo("org.ow2.asm:asm:9.11.1")
    taboo("org.ow2.asm:asm-commons:9.11.1")
    // plugin 模块的测试覆盖命令层纯函数（ProbeFormat 的单位换算与区域无关性）。
    // TabooLib 传递的 junit 5.8.1 与 5.14.4 冲突，故引擎与 launcher 版本配对显式锁死，
    // 保证 JUnit Platform 正常加载。
    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.5")
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed") }
}
