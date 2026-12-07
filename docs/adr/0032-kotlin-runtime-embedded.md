# ADR-0032：Kotlin 运行时环境内嵌发行 jar

## 状态
已接受

## 背景
TabooLib 引导期默认联网下载 Kotlin 运行时（stdlib + 协程），并用内嵌 jar-relocator 在运行时重定位到 `kotlin<版本数字>` 命名空间。首启依赖外网，离线/弱网环境可能加载失败。wcpe 分支版 TabooLib（gradle 插件 2.0.38-wcpe.3 / 运行时 6.3.0-wcpe.3）已为 Kotlin 重定位场景修复 `isKotlinEnvironment()` 探测；gradle 插件 2.0.39-wcpe.6 / 运行时 6.3.0-wcpe.11 起「不下载 Kotlin」由独立键 skip-kotlin-download 表达、与重定向命名空间解耦（此前 skipKotlin 把 kotlin=null 写进 version.properties，会把框架模块重定向到不存在的 kotlinnull 包导致启动崩溃），嵌入路线完整成立。与 SQLite/ASM/SnakeYAML 已内嵌闭包（ADR-27 等）同一条「禁止运行期联网下载」的路线。

## 决策
`kotlin-stdlib` / `kotlinx-coroutines-core(-jvm)` / `org.jetbrains:annotations` 以 `taboo(...)` 打进发行 jar。重命名空间沿用框架既定机制 `kotlin<版本数字>`（2.1.0 即 `kotlin210`，协程 `kotlin210x.coroutines173`），由 taboolibMainTask 自动重定位、全 jar 一致改写。`kotlin/Metadata` 等注解类按框架既有规则保留原始包名——它们是 Kotlin 元数据格式的一部分。`version { skipKotlin = true }` 关闭运行时下载门。taboo 不拉传递依赖，coroutines 的 JVM 实现类（core-jvm）与 stdlib 的 jetbrains annotations 逐一显式声明。

## 理由
- 嵌入后首启不再下载 Kotlin 环境：真机验证服务器 `libraries/` 目录零新增文件，TabooLib 缓存无 kotlin/coroutines 构件。
- 重定位命名空间不能自定义到插件包名 `.libs` 下：框架按 `kotlin<版本数字>.Lazy` 固定探针探测运行环境，改名则探测失败、退回运行时下载，嵌入失去意义。框架原生机制即正确集成点。

## 后果
- 发行 jar 体积约 41MB → 44MB。
- 首启仍下载 TabooLib 框架模块本体与 NMS 服务端 jar（属框架加载机制与版权约束，不在本决策范围）。
- Kotlin 版本升级时 stdlib 内嵌版本须随编译版本同步，命名空间随版本数字自动漂移、无需手工维护。

## 备选方案
- 维持运行时下载：零体积代价，但离线/弱网首启失败的固有风险无法消除。否决。
- 重定位到 `top.wcpe.mc.plugin.serverprobe.libs.*` 自定义命名空间：与框架环境探测硬编码前缀冲突，探测失败即回退下载。否决。
