package top.wcpe.mc.plugin.serverprobe.diagnostics.arthas

import top.wcpe.mc.plugin.serverprobe.core.util.ProbeLogger
import java.lang.instrument.Instrumentation
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

/**
 * Arthas 双运行时的进程内反射适配器。
 *
 * 3 系直接构造内存 Shell；4 系以禁用所有上游端口的官方 Bootstrap 创建会话级任务——命令结果经
 * PackingResultDistributor 收集 ResultModel（不依赖 term 回写，与官方 MCP server 执行方式一致）。
 */
class ArthasMemoryShellRunner(
    private val runtimeDirectory: Path,
    private val instrumentation: () -> Instrumentation?,
) : ArthasCommandRunner, AutoCloseable {
    @Volatile private var legacySpyInitialized = false
    @Volatile private var loader: ArthasIsolatedClassLoader? = null
    @Volatile private var bootstrap: Any? = null

    override fun run(command: String, output: ArthasTaskOutputBuffer) {
        val inst = instrumentation() ?: error("当前 JVM 未提供 Instrumentation，请先以 premain 启动或显式重试 attach")
        val currentLoader = runtimeLoader()
        if (usesModernApi()) {
            initializeModernBootstrap(currentLoader, inst)
            executeModern(currentLoader, command, output)
        } else {
            initializeLegacySpy(currentLoader, inst)
            initializeLegacyBootstrap(currentLoader, inst)
            execute(currentLoader, legacyShellServer(currentLoader, inst), command, output)
        }
    }

    /** 读取指定类的已加载字节码（补丁前自动备份）；类未加载或读取失败返回 null。
     *
     * ## 为什么不是 Instrumentation.getBytecodes
     *
     * 该方法**不存在**。`java.lang.instrument.Instrumentation` 只能改字节码
     * （redefine/retransform），没有任何读取入口——真机实证：
     * `Instrumentation.getMethod("getBytecodes")` 恒抛 NoSuchMethodException。
     * 旧实现就建在这个错误假设上，所以自动备份从来没生效过（日志一直是
     * 「当前 Arthas 控制器未提供字节码备份能力」）。
     *
     * 可行做法：经已加载 Class 拿它的 ClassLoader，用 getResourceAsStream
     * 读 `a/b/C.class`——这是该加载器当前可见的那份字节码，正是打补丁前需要备案的东西。
     * 局限：它等于「加载器眼里的源字节码」，若之前已被别的工具 redefine 过内存副本，
     * 这里拿到的是从资源的原始版本。对「回滚到官版」这个目的而言，这正是想要的。
     */
    fun dumpClassBytes(className: String): ByteArray? {
        val inst = instrumentation()
        if (inst == null) {
            ProbeLogger.warn("字节码备份失败：当前 JVM 未提供 Instrumentation，无法枚举已加载类（$className）")
            return null
        }
        // 同名类可能被多次加载（插件重载/类加载器隔离）；优先取非 bootstrap 加载器的那份，
        // 因为插件类必然由插件自己的 ClassLoader 加载。
        val candidates = inst.allLoadedClasses.filter { it.name == className }
        val target = candidates.firstOrNull { it.classLoader != null } ?: candidates.firstOrNull()
        if (target == null) {
            ProbeLogger.warn("字节码备份失败：类未加载（$className）")
            return null
        }
        val resource = className.replace('.', '/') + ".class"
        val loader = target.classLoader
        return runCatching {
            val stream = if (loader != null) {
                loader.getResourceAsStream(resource)
            } else {
                ClassLoader.getSystemResourceAsStream(resource)
            }
            stream?.use { it.readBytes() }
        }.onSuccess { bytes ->
            if (bytes == null) {
                ProbeLogger.warn("字节码备份失败：加载器拿不到资源 $resource（$className）")
            }
        }.onFailure { error ->
            ProbeLogger.warn("字节码备份失败：读取 $resource 抛异常（$className）：${error.javaClass.simpleName}: ${error.message}")
        }.getOrNull()
    }

    /**
     * 卸载前复位：先还原被增强的字节码，再拆掉 Bootstrap 与隔离加载器。
     *
     * **必须先 reset**：`watch`/`trace`/`monitor` 等增强类命令会 retransform 目标方法，使其每 tick 回调
     * Arthas 的 spy 类。若直接 `destroy` + 关加载器而不还原，被插桩的方法仍会回调已释放的类 → 下一 tick
     * NPE 崩服务器（Java 8 + Arthas 3.1.1 真机 4/4 必现，崩溃点即被插桩方法本身）。
     * reset 由 Arthas 官方命令还原全部增强类，是本类唯一能做该还原的时机（Bootstrap 仍存活）。
     *
     * reset 失败不阻止卸载：此时若不释放线程会阻止 JVM 退出，故记录警告后继续，
     * 由上层把失败原因回报给运维（服务器可能需要重启）。
     */
    override fun close() {
        synchronized(this) {
            resetEnhancedClasses()
            destroyBootstrap()
            loader?.close()
            loader = null
            legacySpyInitialized = false
        }
    }

    /**
     * 执行 Arthas `reset` 还原全部被 retransform 的类，失败只告警不抛出。
     *
     * 走与常规命令相同的执行通道（3 系 ShellServer / 4 系会话），因此不重复实现增强还原逻辑；
     * 输出丢弃即可，只需成功与否。未初始化 Bootstrap 时说明从未增强过，视为已复位。
     */
    private fun resetEnhancedClasses() {
        val currentBootstrap = bootstrap
        val currentLoader = loader
        if (currentBootstrap == null || currentLoader == null) return
        val buffer = ArthasTaskOutputBuffer(RESET_OUTPUT_LIMIT)
        runCatching {
            if (usesModernApi()) {
                executeModern(currentLoader, RESET_COMMAND, buffer)
            } else {
                val inst = instrumentation()
                    ?: error("当前 JVM 未提供 Instrumentation，无法复位增强类")
                execute(currentLoader, legacyShellServer(currentLoader, inst), RESET_COMMAND, buffer)
            }
        }.onFailure { error ->
            // 复位失败也必须继续卸载（否则线程与加载器永不释放、JVM 无法退出），
            // 但必须告警：此时被插桩的方法可能残留回调，服务器有崩溃风险。
            ProbeLogger.warn("Arthas 卸载前复位失败，被增强的字节码可能未还原：${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun runtimeLoader(): ArthasIsolatedClassLoader = loader ?: synchronized(this) {
        loader ?: ArthasIsolatedClassLoader.create(runtimeDirectory).also { loader = it }
    }

    private fun usesModernApi(): Boolean = ArthasRuntimeSelector.usesModernBridge(runtimeDirectory.fileName.toString())

    private fun initializeLegacyBootstrap(loader: ClassLoader, inst: Instrumentation) {
        if (bootstrap != null) return
        synchronized(this) {
            if (bootstrap != null) return
            val type = loader.loadClass("com.taobao.arthas.core.server.ArthasBootstrap")
            // 只初始化 Arthas 进程内执行器；不调用 bind，因此不会启动 Telnet、HTTP 或上游 MCP 端点。
            bootstrap = type.getMethod("getInstance", Int::class.javaPrimitiveType, Instrumentation::class.java)
                .invoke(null, processId(), inst)
        }
    }

    /** 4 系官方会话级无终端执行：job 结果由 PackingResultDistributor 收集 ResultModel，term 仅作占位。 */
    @Suppress("TooGenericExceptionCaught")
    private fun executeModern(loader: ClassLoader, command: String, output: ArthasTaskOutputBuffer) {
        var phase = "获取 Arthas 会话管理器"
        try {
            val currentBootstrap = requireNotNull(bootstrap) { "Arthas Bootstrap 未初始化" }
            val sessionManager = currentBootstrap.javaClass.getMethod("getSessionManager").invoke(currentBootstrap)
            phase = "创建一次性会话"
            val session = sessionManager.javaClass.getMethod("createSession").invoke(sessionManager)
            try {
                val sessionType = loader.loadClass("com.taobao.arthas.core.shell.session.Session")
                val termType = loader.loadClass("com.taobao.arthas.core.shell.term.Term")
                // 输出收集器：4 系命令结果统一走 ResultModel -> ResultDistributor，与官方 MCP server 相同。
                phase = "初始化结果收集器"
                val distributor = loader.loadClass("com.taobao.arthas.core.distribution.impl.PackingResultDistributorImpl")
                    .getConstructor(sessionType).newInstance(session)
                // 无终端 term，但 tt/monitor 等老式命令的实时输出走 term.write 直写——这里同步收集到任务缓冲，
                // 官方无终端执行的 model 主通道不受影响（term 直写仅作补充捕获）。
                val term = Proxy.newProxyInstance(loader, arrayOf(termType)) { proxy, method, args ->
                    when (method.name) {
                        "toString" -> "mcp-memory-term"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "write", "echo", "echoTips" -> {
                            args?.firstOrNull()?.toString()?.let(output::append)
                            proxy
                        }
                        "type" -> "mcp-memory"
                        "width" -> 1000
                        "height" -> 200
                        "lastAccessedTime" -> System.currentTimeMillis()
                        "stdinHandler", "stdoutHandler", "resizehandler",
                        "interruptHandler", "suspendHandler", "closeHandler", "setSession" -> proxy
                        else -> null
                    }
                }
                // 等待逻辑必须响应任务线程中断（取消由 ArthasTaskManager 通过 future.cancel 触发），
                // 故不直接使用官方 CommandExecutorImpl.executeSync（其等待循环吞中断、不响应取消）。
                phase = "创建命令任务"
                val commandManager = sessionManager.javaClass.getMethod("getCommandManager").invoke(sessionManager)
                val jobController = sessionManager.javaClass.getMethod("getJobController").invoke(sessionManager)
                val jobListenerType = loader.loadClass("com.taobao.arthas.core.shell.system.JobListener")
                val jobListener = Proxy.newProxyInstance(loader, arrayOf(jobListenerType)) { proxy, method, args ->
                    when (method.name) {
                        "toString" -> "mcp-memory-job-listener"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        else -> null
                    }
                }
                val tokens = loader.loadClass("com.taobao.arthas.core.shell.cli.CliTokens")
                    .getMethod("tokenize", String::class.java).invoke(null, command)
                val job = jobController.javaClass.getMethod(
                    "createJob",
                    loader.loadClass("com.taobao.arthas.core.shell.system.impl.InternalCommandManager"),
                    List::class.java,
                    sessionType,
                    jobListenerType,
                    termType,
                    loader.loadClass("com.taobao.arthas.core.distribution.ResultDistributor"),
                ).invoke(jobController, commandManager, tokens, session, jobListener, term, distributor)
                phase = "运行命令任务"
                job.javaClass.getMethod("run").invoke(job)
                phase = "等待命令任务"
                try {
                    waitForCompletion(job)
                } catch (error: InterruptedException) {
                    // 取消/超时中断：job.interrupt 是异步终止，先等 arthas job 落终态，再收集 distributor 中
                    // 已产生但未取走的结果（monitor/tt 等长观测任务的超时输出不丢），最后保持取消语义。
                    runCatching {
                        val pending = distributor.javaClass.getMethod("getResults").invoke(distributor) as? List<*> ?: emptyList<Any?>()
                        renderModels(currentBootstrap, loader, output, pending)
                    }
                    throw error
                }
                phase = "收集命令结果"
                val models = distributor.javaClass.getMethod("getResults").invoke(distributor) as? List<*> ?: emptyList<Any?>()
                renderModels(currentBootstrap, loader, output, models)
            } finally {
                runCatching {
                    val sessionId = session.javaClass.getMethod("getSessionId").invoke(session)
                    sessionManager.javaClass.getMethod("removeSession", String::class.java).invoke(sessionManager, sessionId)
                }
            }
        } catch (error: InterruptedException) {
            // 取消/超时中断必须直通：TaskManager 依赖捕获 InterruptedException 将任务归档为 CANCELLED，
            // 若包装成 ArthasExecutionFailure(IllegalStateException) 会被误标为 FAILED 且 phase 误导。
            throw error
        } catch (error: Throwable) {
            throw ArthasExecutionFailure(phase, error)
        }
    }

    /**
     * 官方终端渲染结果：ResultModel 经 ResultViewResolver 找到视图，draw 到伪 CommandProcess
     * （write/echo 回写任务缓冲），输出与 arthas 终端一致；ANSI 控制符与回车清洗为纯文本。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun renderModels(bootstrap: Any, loader: ClassLoader, output: ArthasTaskOutputBuffer, models: List<*>) {
        if (models.isEmpty()) return
        val processType = loader.loadClass("com.taobao.arthas.core.shell.command.CommandProcess")
        val process = Proxy.newProxyInstance(loader, arrayOf(processType)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "mcp-memory-command-process"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "write", "echo", "echoTips" -> {
                    // 每次写入即走有界缓冲，不先把全部模型拼成一个无上限的大字符串。
                    (args?.firstOrNull() as? CharSequence)?.let { value ->
                        if (!output.exhausted()) output.append(value.toString().replace(ANSI_ESCAPE, "").replace("\r", ""))
                    }
                    proxy
                }
                "type" -> "mcp-memory"
                "width" -> 1000
                "height" -> 200
                else -> null
            }
        }
        val resolver = bootstrap.javaClass.getMethod("getResultViewResolver").invoke(bootstrap)
        val resultModelType = loader.loadClass("com.taobao.arthas.core.command.model.ResultModel")
        for (model in models.asSequence().filterNotNull()) {
            if (output.exhausted()) break
            runCatching {
                val view = resolver.javaClass.getMethod("getResultView", resultModelType).invoke(resolver, model)
                    ?: return@runCatching
                view.javaClass.getMethod("draw", processType, model.javaClass).invoke(view, process, model)
            }
        }
    }

    private fun initializeModernBootstrap(loader: ClassLoader, inst: Instrumentation) {
        if (bootstrap != null) return
        synchronized(this) {
            if (bootstrap != null) return
            val parameters = ArthasModernBootstrapSettings.parameters(runtimeDirectory)
            // AsyncProfiler 从 System 属性 one.profiler.libraryPath 定位原生库（ArthasEnvironment 不写系统属性），
            // 必须在 Bootstrap 初始化前显式设置，否则 profiler 命令报 "Can not find libasyncProfiler so"。
            runCatching {
                val library = runtimeDirectory.resolve(ArthasModernBootstrapSettings.asyncProfilerLibraryName()).toString()
                System.setProperty("one.profiler.libraryPath", library)
            }
            val type = loader.loadClass("com.taobao.arthas.core.server.ArthasBootstrap")
            // 4 系 Bootstrap 会统一初始化命令依赖；端口与 MCP endpoint 均显式禁用，不对外监听。
            bootstrap = type.getMethod("getInstance", Instrumentation::class.java, Map::class.java)
                .invoke(null, inst, parameters)
        }
    }

    private fun destroyBootstrap() {
        bootstrap?.let { value ->
            val termination = workerTermination(value)
            runCatching { value.javaClass.getMethod("destroy").invoke(value) }
            termination?.let(::awaitWorkerTermination)
        }
        bootstrap = null
    }

    private fun workerTermination(value: Any): Any? = runCatching {
        val field = value.javaClass.getDeclaredField("workerGroup")
        field.isAccessible = true
        field.get(value)?.let { worker -> worker.javaClass.getMethod("terminationFuture").invoke(worker) }
    }.getOrNull()

    private fun awaitWorkerTermination(termination: Any) {
        runCatching {
            termination.javaClass.getMethod("awaitUninterruptibly", Long::class.javaPrimitiveType, TimeUnit::class.java)
                .invoke(termination, WORKER_SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    private fun initializeLegacySpy(loader: ClassLoader, inst: Instrumentation) {
        if (legacySpyInitialized) return
        synchronized(this) {
            if (legacySpyInitialized) return
            inst.appendToBootstrapClassLoaderSearch(JarFile(runtimeDirectory.resolve("arthas-spy.jar").toFile()))
            val weaver = loader.loadClass("com.taobao.arthas.core.advisor.AdviceWeaver")
            val bootstrap = loader.loadClass("com.taobao.arthas.agent.AgentBootstrap")
            val spy = Class.forName("java.arthas.Spy", true, null)
            val callbacks = arrayOf(
                weaver.getMethod(
                    "methodOnBegin",
                    Int::class.javaPrimitiveType,
                    ClassLoader::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Any::class.java,
                    Array<Any>::class.java,
                ),
                weaver.getMethod("methodOnReturnEnd", Any::class.java),
                weaver.getMethod("methodOnThrowingEnd", Throwable::class.java),
                weaver.getMethod(
                    "methodOnInvokeBeforeTracing",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                ),
                weaver.getMethod(
                    "methodOnInvokeAfterTracing",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                ),
                weaver.getMethod(
                    "methodOnInvokeThrowTracing",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                ),
                bootstrap.getMethod("resetArthasClassLoader"),
            )
            // Method.invoke / getMethod 均为 Java 变长参数,反射展开必须使用 spread。
            @Suppress("SpreadOperator")
            spy.getMethod("initForAgentLauncher", ClassLoader::class.java, *Array(7) { java.lang.reflect.Method::class.java })
                .invoke(null, loader, *callbacks)
            legacySpyInitialized = true
        }
    }

    private fun legacyShellServer(loader: ClassLoader, inst: Instrumentation): Any {
        val options = loader.loadClass("com.taobao.arthas.core.shell.ShellServerOptions").getConstructor().newInstance()
        options.javaClass.getMethod("setInstrumentation", Instrumentation::class.java).invoke(options, inst)
        options.javaClass.getMethod("setPid", Int::class.javaPrimitiveType).invoke(options, processId())
        val shellServerType = loader.loadClass("com.taobao.arthas.core.shell.impl.ShellServerImpl")
        val server = shellServerType.getConstructor(options.javaClass).newInstance(options)
        val resolver = loader.loadClass("com.taobao.arthas.core.command.BuiltinCommandPack").getConstructor().newInstance()
        val resolverType = loader.loadClass("com.taobao.arthas.core.shell.command.CommandResolver")
        server.javaClass.getMethod("registerCommandResolver", resolverType).invoke(server, resolver)
        server.javaClass.getMethod("setClosed", Boolean::class.javaPrimitiveType).invoke(server, false)
        return server
    }

    /** 3 系内存 Shell 执行（legacy）：每任务独立 server，结束时关闭回收。 */
    private fun execute(
        loader: ClassLoader,
        server: Any,
        command: String,
        output: ArthasTaskOutputBuffer,
    ) {
        var phase = "创建 Shell 配置"
        // 反射链路上的 Error(如 LinkageError)也必须归档为任务失败,故 catch(Throwable) 有意为之。
        @Suppress("TooGenericExceptionCaught")
        try {
            phase = "创建内存终端"
            val term = memoryTerm(loader, output)
            val termType = loader.loadClass("com.taobao.arthas.core.shell.term.Term")
            val shell = server.javaClass.getMethod("createShell", termType).invoke(server, term)
            phase = "初始化 Shell"
            shell.javaClass.getMethod("init").invoke(shell)
            phase = "创建命令任务"
            val job = shell.javaClass.getMethod("createJob", String::class.java).invoke(shell, command)
            phase = "运行命令任务"
            job.javaClass.getMethod("run").invoke(job)
            phase = "等待命令任务"
            try {
                waitForCompletion(job)
            } finally {
                runCatching { server.javaClass.getMethod("setClosed", Boolean::class.javaPrimitiveType).invoke(server, true) }
            }
        } catch (error: InterruptedException) {
            // 与 executeModern 一致：取消/超时中断直通，保持任务 CANCELLED 语义。
            throw error
        } catch (error: Throwable) {
            throw ArthasExecutionFailure(phase, error)
        }
    }

    private fun memoryTerm(loader: ClassLoader, output: ArthasTaskOutputBuffer): Any {
        val term = loader.loadClass("com.taobao.arthas.core.shell.term.Term")
        return Proxy.newProxyInstance(loader, arrayOf(term)) { proxy, method, args ->
            when (method.name) {
                "write", "echo" -> { output.append(args?.firstOrNull()?.toString() ?: ""); proxy }
                "type" -> "mcp-memory"
                "width" -> 200
                "height" -> 80
                "lastAccessedTime" -> System.currentTimeMillis()
                "close", "readline" -> null
                else -> proxy
            }
        }
    }

    private fun waitForCompletion(job: Any) {
        // 只在当前任务内复用，避免跨运行时持有隔离类加载器。
        val status = job.javaClass.getMethod("status")
        try {
            while (status.invoke(job).toString() == "RUNNING") Thread.sleep(JOB_POLL_MILLIS)
        } catch (interrupted: InterruptedException) {
            // 取消通常发生在休眠期间；中断通知失败也不能覆盖原始取消语义。
            runCatching {
                val handled = job.javaClass.getMethod("interrupt").invoke(job) == true
                val started = System.nanoTime()
                while (handled && System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(JOB_TERMINATE_WAIT_MILLIS)) {
                    if (status.invoke(job).toString() != "RUNNING") break
                    Thread.sleep(JOB_DRAIN_POLL_MILLIS)
                }
            }
            // 两版运行时都允许命令不注册中断处理器；未处理或等待后仍运行时只终止当前任务。
            runCatching {
                if (status.invoke(job).toString() == "RUNNING") job.javaClass.getMethod("terminate").invoke(job)
            }
            throw interrupted
        }
    }

    private fun processId(): Int = java.lang.management.ManagementFactory.getRuntimeMXBean().name.substringBefore('@').toInt()

    private companion object {
        const val WORKER_SHUTDOWN_WAIT_MILLIS = 1_000L
        const val JOB_TERMINATE_WAIT_MILLIS = 3_000L
        const val JOB_POLL_MILLIS = 20L
        const val JOB_DRAIN_POLL_MILLIS = 50L
        /** 卸载前复位命令：还原全部被 retransform 的类，避免卸载后回调已释放的 Arthas 类而崩溃。 */
        const val RESET_COMMAND = "reset"
        /** 复位输出仅用于诊断，无需保留完整内容。 */
        const val RESET_OUTPUT_LIMIT = 4_096
        private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;]*[A-Za-z]")
    }
}

/** 4 系官方 Bootstrap 的最小本地配置，禁止创建任何 TCP 或 Tunnel 连接。 */
internal object ArthasModernBootstrapSettings {

    fun parameters(runtimeDirectory: Path): Map<String, String> = linkedMapOf(
        "arthas.home" to runtimeDirectory.toString(),
        "arthas.outputPath" to runtimeDirectory.resolve("output").toString(),
        "arthas.telnetPort" to "-1",
        "arthas.httpPort" to "-1",
        "arthas.mcpEndpoint" to "",
        // AsyncProfiler 按 one.profiler.libraryPath 定位原生库；内存 Shell 模式无 arthas 目录部署，
        // 显式指向闭包内当前平台的库文件（profiler 命令依赖）。
        "one.profiler.libraryPath" to runtimeDirectory.resolve(asyncProfilerLibraryName()).toString(),
    )

    /** 当前 JVM 平台的 async-profiler 原生库文件名（Linux 用无后缀 .so，Mac 用 .dylib 原名）。 */
    fun asyncProfilerLibraryName(): String {
        val os = System.getProperty("os.name").lowercase()
        return if (os.contains("mac")) "libasyncProfiler-mac.dylib" else "libasyncProfiler.so"
    }
}

/** 仅携带固定执行阶段，不保留用户命令原文。 */
class ArthasExecutionFailure(val phase: String, cause: Throwable) : IllegalStateException(cause)
