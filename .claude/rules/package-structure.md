# 包结构规范（防结构漂移）

> 约束 Kotlin/Java 源码的包组织。目标：任何一个包扫一眼就知道装什么、不该装什么；
> 新类归属有明确答案，而不是「哪个包都还行」最后全堆在一个包里。

## 1. 按职责分层，不按技术类型分层

- 业务域/功能域包内**必须**再按「职责」或「子域」细分子包，禁止同一包内平铺超过 **8 个**类文件。
- 划分子包的第一依据是**业务子域**（与动作的命名分组对齐，如 `player.*` / `world.*` / `config.*`），
  第二依据是**职责层**（入口分发 / 读取侧 / 写入侧 / 值编码 / 基础设施）。
- **禁止**按 `util` / `helper` / `common` / `misc` 这类无语义的桶分包——那是逃避归类。
  真正的跨域工具进本模块已有的 `core/util` 或就近放在使用方包内。

## 2. 包的粒度参考线

- 一个包 **3~8 个类**最健康；超过 8 个先问自己「是不是两个职责混在一起了」。
- 少于 3 个不一定是问题（小而聚焦的包合法），但若相邻几个小包共享大量 internal 细节，
  说明切错了缝，应合并或重新划。
- 单一文件超过 ~400 行、或一个 object 方法超过 ~10 个，先拆类再谈分包——
  分包解决不了上帝类。

## 3. 入口类与实现类的隔离

- 对外注册/装配入口（`BusinessProvider`、`@Service` 宿主、事件监听宿主）留在**域包根部**，
  让扫包名就能找到「这个域从哪进」。
- 实现细节类（读取器、写入器、编辑器、反射工具、值编码）进子包，
  并用 `internal` 收紧可见性——Kotlin 的 `internal` 是模块级，分包不影响调用，没有理由不拆。

## 4. 动作命名与子包对齐

- 桥/业务域的动作名若已按 `域.子域.动作` 分层（如 `world.update` / `player.admin` / `config.set`），
  子包划分**必须**与这套子域对齐：`world.*` 动作的实现进 `world` 子包，`config.*` 进 `config` 子包。
- 读取动作的实现进 `read`（或 `query`）子包，写入动作的实现进 `write`（或 `admin`/`control`）子包——
  读写分离是本项目的既有纪律（见架构不变量），包结构要把它显式化。

## 5. 测试包跟随主包

- `src/test` 的包结构镜像 `src/main`：被测类进了哪个子包，测试就进同路子包。
  禁止测试全平铺在域根包而主代码已分层（或反过来）。

## 反例（PR #71 的 serverops，24 类平铺）

```
bridge/serverops/
  ServerOpsBusinessProvider.kt     ← 入口（合法在根部）
  ServerOpsMainThread.kt           ← 基础设施
  ServerOpsConfigStore.kt          ← config 子域
  ServerOpsPlayerAdmin.kt          ← player 子域
  ServerOpsWorldAdmin.kt           ← world 子域
  ServerOpsRuntimeReader.kt        ← read 侧
  ServerOpsValues.kt               ← 值编码
  ... 共 24 个全在根部
```

正例结构（对齐动作子域）：

```
bridge/serverops/
  ServerOpsBusinessProvider.kt     ← 入口分发，留在根部
  ServerOpsFailure.kt              ← 域级错误类型，留根部
  ServerOpsPayload.kt              ← 入参解析，留根部（所有动作共用）
  infra/
    MainThread.kt                  ← 主线程切换
    Operations.kt                  ← 跨超时操作登记
    Reflect.kt                     ← Paper 反射工具
  config/
    ConfigStore.kt / YamlTextEditor.kt / PropertiesTextEditor.kt / Values.kt
  read/
    StatusReader.kt / RuntimeReader.kt / Introspect.kt / JvmReader.kt
  write/
    Control.kt / RuntimeSettings.kt / WorldSettings.kt
  player/
    PlayerAdmin.kt
  world/
    WorldAdmin.kt
  server/
    ServerAdmin.kt / CommandCenter.kt / Messaging.kt / Extras.kt
```

> 类名里的 `ServerOps` 前缀在进了子包后可以去掉（包名已经表达了域），
> 但这不是硬性要求；硬性要求是**分包本身**。

## 红线

- 新增类时「不知道放哪就丢根包」= 结构漂移，评审应打回。
- 一个 PR 新增 ≥5 个类且全平铺在同一包，必须在 PR 描述里说明「为什么不该分」，
  否则默认应当分包后再审。
