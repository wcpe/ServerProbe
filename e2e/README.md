# ServerProbe E2E

此目录以 mc-testkit 在真实 Paper 1.20.1 服务端上验收 ServerProbe。

mc-testkit 是跨平台 Gradle 插件：自带服务端下载、启动与停止，Linux 与 Windows 均可直接运行
（服务端 jar 缓存在 `~/.gradle/caches/mc-testkit-jars/`）。

```powershell
# Windows
.\gradlew.bat e2eReadApi --no-daemon --console=plain
.\gradlew.bat e2eStorageSpi --no-daemon --console=plain
.\gradlew.bat e2eBridgeFixture --no-daemon --console=plain
.\gradlew.bat e2eChunkFixture --no-daemon --console=plain
.\gradlew.bat e2eTopicFixture --no-daemon --console=plain
.\gradlew.bat e2eHealthFixture --no-daemon --console=plain
.\gradlew.bat e2eReloadFixture --no-daemon --console=plain
```

```bash
# Linux / macOS
./gradlew e2eReadApi --no-daemon --console=plain
./gradlew e2eStorageSpi --no-daemon --console=plain
./gradlew e2eBridgeFixture --no-daemon --console=plain
./gradlew e2eChunkFixture --no-daemon --console=plain
./gradlew e2eTopicFixture --no-daemon --console=plain
./gradlew e2eHealthFixture --no-daemon --console=plain
./gradlew e2eReloadFixture --no-daemon --console=plain
```

> 桥能力的四个新场景（`chunk` / `topic` / `health` / `reload`）各自有独立的状态机 fixture，
> 共用 `WebSocketFixtureServer` 的握手与帧编解码。**断言逐项写入结果文件**
> （`build/mc-testkit/results/<scenario>.properties` 的 `assertions.passed/total`
> 与 `assert.*` 键），失败时 `assertions.failed.names` 会点名具体哪一条没过——
> 不要只看 `status=PASS`。

## 正式发布前的 13 项验收

[正式发布](../.github/workflows/release.yml)只构建一次候选 jar，将它交给[真机工作流](../.github/workflows/e2e.yml)，核对成功结果、提交、版本及 jar 的 SHA-256 后才发布。手动运行选 `all`，可指定裸版本号（例如 `0.9.0`）；`batch1` 只跑第一行，不能代替发版验收。

| 批次 | 验收内容 | 数量 |
| --- | --- | ---: |
| Paper 基础 | 只读 API、存储 SPI、回环桥 | 3 |
| MCP | Paper、Paper Java 21、Spigot、BungeeCord、Velocity | 5 |
| Folia 1.21.4 | 双区监控与导出、网络取证，均需启动协议 bot | 2 |
| 托管 | BungeeCord、Velocity、401/403 拒绝与恢复 | 3 |

串行运行各场景，使用独立的结果目录；代理场景必须使用 `Via` 任务，Folia 两项必须使用 `WithBot`。`verifyE2eResults` 按工作流 `ALL_SCENARIOS` 逐项检查 `build/mc-testkit/results/<场景>.properties`，缺文件和非 `status=PASS` 都算失败。依赖外部闭源插件的场景不在此清单内。

### 本地验证 ServerOps 配置写入

`serverops-realtime` 是额外的双机器人场景。用 `./gradlew e2eServeropsRealtimeWithBot verifyE2eResults -PexpectedScenarios=serverops-realtime` 同时启动两个机器人并验证结果。直连任务 `e2eServeropsRealtime` 需要另行启动机器人。

同一次调用中，`verifyE2eResults` 会等所选场景完成后再读取结果。单独运行该任务只校验已有结果，不会启动服务器。结果目录里其他场景的失败记录也会使校验失败。

### 本地复现 BungeeCord

工作流从官方发布下载 b2119，命中缓存也要核验摘要。手动复验时先设置同一个环境变量，避免旧版 mc-testkit 查询已失效的 Jenkins 接口：

```bash
set -euo pipefail
jar="$HOME/.gradle/caches/mc-testkit-jars/BungeeCord-b2119.jar"
mkdir -p "$(dirname "$jar")"
sha=3c5465b7800e6be44837450d57684c2f48c9fcb8f30be168d57b9f128704bfbb
if ! printf '%s  %s\n' "$sha" "$jar" | sha256sum -c -; then
  curl -fsSL --retry 3 -o "$jar.part" https://github.com/SpigotMC/BungeeCord/releases/download/build/b2119/BungeeCord.jar
  printf '%s  %s\n' "$sha" "$jar.part" | sha256sum -c -
  mv "$jar.part" "$jar"
fi
export MC_TESTKIT_E2E_BUNGEECORD_JAR="$jar"
./gradlew e2eMcpDiagnosticsBungeeViaBungeeMcp
./gradlew e2eManagedConfigBungeeViaBungeeManaged
```

### 第一批的断言

- `read-api`：独立第三方插件经公开只读门面读取 TPS、MSPT 与启动画像。
- `storage-spi`：独立第三方插件安装 `MetricStore`，验证真实写入和关闭注册后的默认存储回退。
- `bridge-fixture`：测试运行时生成随机回环地址与一次性凭据；本地 RFC 6455 Worker fixture 验证 hello/ping、manifest、命令回执、业务事件、失败/超时及超时后的恢复。

FR9 不依赖或修改 JianManager，也不接入 MultiCurrencyEconomy 或 AllinInventorySync 的真实服务端。

### CPU、地图与 GC

[本机性能验收](performance/README.md)覆盖构建与压测互斥、离线地图准备、双区域线程复测和 JFR 暂停窗口统计。
