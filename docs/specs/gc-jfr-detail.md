# MCP JVM 与 JFR 按需诊断

## 1. 用途

通过 JM 的 `probe_tools` 查看当前实例实际可用的工具，再用 `probe_diagnose` 调用。下列接口均按请求执行，查询不要求开启 debug。JM 可按权限进一步限制目录。BC 只有在插件桥实际启用时才订阅玩家路由，关闭或热重载插件桥会同步移除相应监听。Netty 流量汇总独立运行。

## 2. 读取 JVM

| 工具 | 读取内容 | 注意事项 |
| --- | --- | --- |
| `gc_snapshot` | 按收集器返回累计次数、总时间、最近 GC 编号、启动后时间、持续时间和回收后全堆用量 | 只读，不向前移动差分窗口。堆池信息不全时返回空值。并发收集的持续时间不能用作暂停时间 |
| `gc_events` | 各收集器次数和时间增量 | 与 `gc_stats` 共用一个请求驱动的窗口，首次读取增量为零 |
| `gc_stats` | 堆和非堆用量、内存池、GC 累计值和窗口增量 | 比较两个时点优先用 `gc_snapshot` |
| `jvm_flags` | 预选的堆、收集器、编译和 CPU 参数以及取值来源 | 略过 JVM 不支持的选项 |
| `jvm_memory` | 直接缓冲区、映射缓冲区、非堆池、编译耗时和 NMT 汇总 | 未启用 NMT 时其余字段仍可用，接口不会修改启动参数 |
| `thread_allocations` | 按累计分配量降序列出存活线程，默认 30 条，`limit` 可取 1–256 | 不抓栈。仅对 JVM 启动时间相同、两次都出现的线程 ID 求差值，线程退出或截断时不能当作完整进程分配量 |
| `jfr_recordings` | JVM 当前录制编号、状态、开始时间、大小及上限 | 包含 JVM 启动时创建的录制。JFR 尚未初始化时返回空清单，缺少模块时返回不可用 |

## 3. 短时录制

1. 先检查 `jfr_recordings`。内嵌 Arthas 的 `jfr status` 可能只列出它自己管理的录制。
2. 调用 `jfr_start`。可选 `settings` 为 `default` 或 `profile`。需要定时落盘时传入 `{"settings":"profile","durationSeconds":30,"artifactName":"diagnosis.jfr"}`，时长范围 1–3600 秒。未设置时长的录制须主动停止。
3. 用 `arthas_task_status` 和 `arthas_task_output` 核对结果。手动录制期间，`jfr_dump` 导出当前内容并保留录制，`jfr_stop` 停止并导出。两者接受 `recordingId` 和新工件名 `artifactName`。默认编号从最近一次成功的启动回执提取，无法确定时拒绝猜测。多用户并发排查务必明确指定本次编号。
4. 通过 `artifact_list` 确认文件非空，用 `artifact_read_binary` 分片取回，按需清理。原始录制可能包含进程路径和参数，发布前只提取必要的汇总。

分析完整安全点需要有对应编号的 `jdk.SafepointBegin` 和 `jdk.SafepointEnd`。默认模板不保证记录两类事件。采样启动、类重定义和导出本身会产生额外工作，比较窗口应排除这些操作。该功能不支持远程任意设置文件、自动调优或长期保存。
