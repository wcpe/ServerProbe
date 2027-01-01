# 本机性能验收

仅操作 mc-testkit 的独立测试目录。使用 Linux、Python 3.10+、JDK 21 和项目指定的测试工具链。在仓库根目录执行以下命令。默认测试仍可从空地图启动。

## 错开编译与负载

`cpu_guard.py` 让同一检出目录下通过该入口启动的构建和负载互斥。构建选取至多两个物理核各一个逻辑 CPU，降低子进程的调度优先级，并限制 Go 并行度。使用全新的 Gradle 进程，避免已运行的守护进程沿用旧调度参数。压测要求整机 CPU 连续 5 个一秒窗口不超过 70%。超过总等待时间返回 75，不启动新任务。

```bash
python3 -B e2e/performance/cpu_guard.py build ./gradlew --no-daemon --max-workers=2 --no-parallel -Pkotlin.compiler.execution.strategy=in-process build verifyBytecodeGate
```

负载命令也要通过同一入口。可在 `load` 之前指定 `--wait 900 --max-busy 70`。它不会限制其它项目或正在运行的服务器，也不能保证测试中途没有新的主机负载。比较时同时记录宿主机 CPU、游戏线程 CPU 和每个 tick 的耗时。机器繁忙时，以实际观测为准。

## 提前生成地图

先完成上面的构建。保留同一个提交、构建版本和服务端版本，串行执行准备和验收。准备场景无需玩家，每拍只补齐空余的请求位，最多同时等待 4 个异步区块请求。Folia 用一条区域线程初始化新世界，在所属区域申请区块。所有请求完成后才通知框架保存并关闭。

```bash
python3 -B e2e/performance/cpu_guard.py load ./gradlew --no-daemon --max-workers=1 -x :plugin:jar -x :plugin:taboolibMainTask e2eTerrainPaper e2eTerrainFolia
python3 -B e2e/performance/terrain.py paper
python3 -B e2e/performance/terrain.py folia
```

- Paper 1.20.1 为固定种子的自然地形，主世界出生点半径 28 个区块。关闭下界和末地，适合单世界漫游。
- Folia 1.21.4 包含主世界、下界和末地，每个世界覆盖出生点和验收原点各 12 个区块半径，重叠坐标只统计一次。正式测量使用两条区域线程。
- 导出时核对场景断言、世界初始化状态和 Anvil 区块位置表。只拷贝地图元数据、区块、实体和兴趣点数据，再加仓库内的测试参数。导出目录为 `.tmp/performance/maps/<平台>-<版本>`。保留既有快照，换图前需移走旧模板。禁止把生成中的目录当作模板。
- 地图为有限区域，机器人超出范围后仍可能生成新区块。验收同时记录新生成区块数。预生成不等于把所有区块常驻内存。

### 复测

`-PusePreparedTerrain=true` 只影响共用 `paper` 和 `folia` 后端的场景。测试框架将模板复制到本轮临时运行目录，原始模板不接收回写。没有对应的模板时，应先完成导出。

```bash
python3 -B e2e/performance/cpu_guard.py load ./gradlew --no-daemon --max-workers=1 -x :plugin:jar -x :plugin:taboolibMainTask -PusePreparedTerrain=true e2eReadApi e2eFoliaObservedRegionsWithBot
```

## 离线检查 GC

在隔离测试进程的启动阶段开启 JFR，测量窗口从预热完成后开始。保留 GC 暂停、GC 一级与二级阶段、类统计、安全点开始和结束事件。同时启用 `jdk.G1GarbageCollection` 和 `jdk.GCCPUTime` 可以区分普通、混合和并发启动时的疏散，核对收集器消耗的 CPU 时间。使用 JDK 17 或更新版本，传入记录文件及窗口起止的 Unix 毫秒。输出只包含回收统计。原始录制可能含路径和进程参数，应保留在本地。

```bash
java e2e/performance/GcWindow.java "$RECORDING" "$START_MS" "$END_MS" > pauses.csv
```

按暂停起点落入左闭右开区间选取记录。只计算最外层暂停，单独列出 Remark 中类卸载耗时。回收前后堆用量和 CPU 计数仅填写 G1 年轻代事件。CPU 计时分辨率低于暂停计时，多工作线程的用户态和内核态时间之和可能大于经过时间。建议同时用 `-Xlog:gc*,gc+phases=debug,safepoint:file=gc.log:uptimemillis,level,tags:filecount=2,filesize=10m` 采集隔离服日志，按同一 JVM 的 GC 编号核对 `Evacuate Collection Set`。空字段表示没有可用子事件或堆快照。安全点按编号配对，其时间可能已包含 GC。短窗口可能没有足够的类计数样本。不要把类卸载时间加到 Remark 上，也不要把并发回收整个周期视为停顿。

`python3 -B -m unittest discover -s e2e/performance` 可检查 CPU 门槛、互斥和地图校验逻辑。
