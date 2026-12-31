package top.wcpe.mc.plugin.serverprobe.e2e.mcp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** 四个平台共用的 MCP HTTP JSON-RPC 验收客户端。 */
public final class McpDiagnosticsE2eSupport {

    private static final String SCENARIO_ENV = "MC_TESTKIT_E2E_SCENARIO";
    private static final String RESULT_ENV = "MC_TESTKIT_E2E_RESULT_FILE";
    private static final String PORT_ENV = "SERVERPROBE_MCP_PORT";
    private static final int RETRIES = 30;

    private McpDiagnosticsE2eSupport() {
    }

    /** 在插件加载后等待 MCP 启动，并验证协议握手、工具清单、原生状态与平台命令。 */
    public static void verifyPlatform(String scenario, String command) {
        if (!scenario.equals(System.getenv(SCENARIO_ENV))) return;
        String resultPath = System.getenv(RESULT_ENV);
        if (resultPath == null || resultPath.trim().isEmpty()) return;
        try {
            verifyEventually(command);
            writeResult(new File(resultPath), true, " MCP 平台命令与原生状态验收通过");
        } catch (Exception exception) {
            writeResult(new File(resultPath), false, failureMessage(exception));
        }
    }

    /** 供 Paper Java21 harness 在通用验证之后追加结构化 Arthas 验收。 */
    public static void verifyPlatformAndModernArthas(String scenario, String command, ModernArthasProbe probe) {
        if (!scenario.equals(System.getenv(SCENARIO_ENV))) return;
        String resultPath = System.getenv(RESULT_ENV);
        if (resultPath == null || resultPath.trim().isEmpty()) return;
        try {
            verifyEventually(command);
            probe.verify(new Client(port()));
            writeResult(new File(resultPath), true, " MCP、平台命令与 Arthas 4.3.2 验收通过");
        } catch (Exception exception) {
            writeResult(new File(resultPath), false, failureMessage(exception));
        }
    }

    /** Java8 场景只接受已提取 3.1.1 运行时后的真实类搜索命令。 */
    public static void verifyJava8ClassSearch(String scenario, File pluginDirectory, String classPattern) {
        if (!scenario.equals(System.getenv(SCENARIO_ENV))) return;
        String resultPath = System.getenv(RESULT_ENV);
        if (resultPath == null || resultPath.trim().isEmpty()) return;
        try {
            verifyEventually("list");
            File core = new File(pluginDirectory, "mcp-workspace/arthas/3.1.1/arthas-core.jar");
            require(core.isFile(), "Java8 未提取 Arthas 3.1.1 runtime");
            Client client = new Client(port());
            String taskId = client.task("arthas_execute", "{\"command\":\"sc " + json(classPattern) + "\",\"timeoutMillis\":5000}");
            String output = client.awaitSuccess(taskId, "sc");
            require(output.contains(classPattern.replace("*", "")), "Arthas 3.1.1 类搜索未返回目标类");
            writeResult(new File(resultPath), true, " Java8 Arthas 3.1.1 类搜索验收通过");
        } catch (Exception exception) {
            writeResult(new File(resultPath), false, failureMessage(exception));
        }
    }

    private static void verifyEventually(String command) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            try {
                verify(new Client(port()), command);
                return;
            } catch (Exception exception) {
                last = exception;
                Thread.sleep(1_000L);
            }
        }
        throw new IllegalStateException("等待 MCP 就绪超时：" + failureMessage(last), last);
    }

    private static void verify(Client client, String command) throws Exception {
        Map<String, Object> init = rpcResult(client.request("initialize", "{}"), "initialize");
        require(!McpJson.stringField(init, "protocolVersion", "initialize").isEmpty(), "initialize 协议版本为空");
        Map<String, Object> listed = rpcResult(client.request("tools/list", "{}"), "tools/list");
        Set<String> names = new HashSet<>();
        for (Object item : McpJson.arrayField(listed, "tools", "tools/list")) {
            Map<String, Object> tool = McpJson.object(item, "tools/list.tools[]");
            names.add(McpJson.stringField(tool, "name", "tools/list.tools[]"));
        }
        for (String name : new String[] {"server_status", "server_command", "thread_top", "thread_dump", "thread_deadlocks",
            "gc_snapshot", "jvm_flags", "jvm_memory", "thread_allocations", "jfr_recordings", "jfr_start", "jfr_dump", "jfr_stop",
            "player_lookup", "diagnostic_bundle", "log_tail", "log_search", "network_forensics_query", "network_forensics_status"}) {
            require(names.contains(name), "tools/list 缺少工具 " + name);
        }
        resultObject(client.call("server_status", "{}"), "server_status");
        verifyNativeThreads(client);
        verifyJvmMetrics(client);
        verifyPlayerLookup(client);
        Map<String, Object> bundle = resultObject(client.call("diagnostic_bundle", "{}"), "diagnostic_bundle");
        McpJson.objectField(bundle, "serverStatus", "diagnostic_bundle");
        verifyLogTailLevel(client);
        verifyForensics(client);
        String response = client.call("server_command", "{\"command\":\"" + json(command) + "\"}");
        McpJson.booleanField(resultObject(response, "server_command"), "success", "server_command");
    }

    /** 走真实的 MCP 注册表和 JSON 序列化。仅查询已有计数和录制，未启用的能力必须显式降级。 */
    private static void verifyJvmMetrics(Client client) throws Exception {
        Map<String, Object> gc = resultObject(client.call("gc_snapshot", "{}"), "gc_snapshot");
        require(McpJson.numberField(gc, "startTimeMs", "gc_snapshot").longValue() > 0, "GC 快照缺少 JVM 启动时间");
        McpJson.arrayField(gc, "collectors", "gc_snapshot");

        Map<String, Object> flags = resultObject(client.call("jvm_flags", "{}"), "jvm_flags");
        if (McpJson.booleanField(flags, "available", "jvm_flags")) {
            require(!McpJson.arrayField(flags, "options", "jvm_flags").isEmpty(), "JVM 选项缺少白名单值");
        } else {
            McpJson.stringField(flags, "reason", "jvm_flags");
        }
        Map<String, Object> memory = resultObject(client.call("jvm_memory", "{}"), "jvm_memory");
        McpJson.arrayField(memory, "buffers", "jvm_memory");
        McpJson.arrayField(memory, "nonHeapPools", "jvm_memory");
        if (!McpJson.booleanField(memory, "nmtAvailable", "jvm_memory")) {
            McpJson.stringField(memory, "nmtReason", "jvm_memory");
        }

        Map<String, Object> allocated = resultObject(client.call("thread_allocations", "{\"limit\":2}"), "thread_allocations");
        if (McpJson.booleanField(allocated, "available", "thread_allocations")) {
            List<Object> top = McpJson.arrayField(allocated, "threads", "thread_allocations");
            require(!top.isEmpty() && top.size() <= 2, "线程分配查询未按限制返回");
            for (Object item : top) {
                Map<String, Object> thread = McpJson.object(item, "thread_allocations.threads[]");
                require(McpJson.numberField(thread, "allocatedBytes", "thread_allocations").longValue() >= 0, "分配字节为负");
            }
        } else {
            McpJson.stringField(allocated, "reason", "thread_allocations");
        }

        Map<String, Object> jfr = resultObject(client.call("jfr_recordings", "{}"), "jfr_recordings");
        if (McpJson.booleanField(jfr, "available", "jfr_recordings")) {
            boolean initialized = McpJson.booleanField(jfr, "initialized", "jfr_recordings");
            List<Object> recordings = McpJson.arrayField(jfr, "recordings", "jfr_recordings");
            require(initialized || recordings.isEmpty(), "未初始化 JFR 不应返回录制");
        } else {
            McpJson.stringField(jfr, "reason", "jfr_recordings");
        }
    }

    /**
     * thread_top / thread_dump 的逐字段契约：过滤参数生效、字段齐全、排名按累计 CPU 时间倒序、死锁列表为数组。
     *
     * <p>只断言与运行环境无关的部分：线程集合因平台与负载而异，因此过滤用一个必然不存在的名字证明
     * "过滤后为空"，再用空过滤的结果证明字段与排序。</p>
     */
    private static void verifyNativeThreads(Client client) throws Exception {
        Map<String, Object> noMatch = resultObject(client.call("thread_top", "{\"nameContains\":\"nonexistent-thread-xyz\"}"), "thread_top 过滤");
        boolean available = Boolean.TRUE.equals(noMatch.get("available"));
        if (available) {
            require(McpJson.arrayField(noMatch, "threads", "thread_top").isEmpty(), "thread_top 名称过滤未生效：" + noMatch);
        } else {
            // 不可用时只有 available/reason，没有 threads：这是契约而不是缺字段
            McpJson.stringField(noMatch, "reason", "thread_top 不可用");
        }

        Map<String, Object> top = resultObject(client.call("thread_top", "{}"), "thread_top");
        boolean topAvailable = Boolean.TRUE.equals(top.get("available"));
        require(topAvailable == available, "thread_top 两次调用的 available 不一致：" + available + " / " + topAvailable);
        if (!available) {
            // JVM 未启用线程 CPU 时间时必须给出可读原因，而不是空对象
            McpJson.stringField(top, "reason", "thread_top 不可用");
        } else {
            List<Object> threads = McpJson.arrayField(top, "threads", "thread_top");
            require(!threads.isEmpty(), "thread_top 未返回任何线程");
            long previous = Long.MAX_VALUE;
            for (Object item : threads) {
                Map<String, Object> row = McpJson.object(item, "thread_top.threads[]");
                McpJson.numberField(row, "id", "thread_top.threads[]");
                McpJson.stringField(row, "name", "thread_top.threads[]");
                McpJson.stringField(row, "state", "thread_top.threads[]");
                long cpu = McpJson.numberField(row, "cpuTimeNanos", "thread_top.threads[]").longValue();
                require(cpu >= 0, "thread_top.cpuTimeNanos 为负：" + row);
                require(cpu <= previous, "thread_top 未按累计 CPU 时间倒序：" + cpu + " 出现在 " + previous + " 之后");
                previous = cpu;
            }
            String firstState = McpJson.stringField(McpJson.object(threads.get(0), "thread_top.threads[0]"), "state", "thread_top");
            Map<String, Object> byState = resultObject(client.call("thread_top", "{\"state\":\"" + json(firstState) + "\"}"), "thread_top 状态过滤");
            for (Object item : McpJson.arrayField(byState, "threads", "thread_top 状态过滤")) {
                require(firstState.equals(McpJson.stringField(McpJson.object(item, "thread_top.threads[]"), "state", "thread_top 状态过滤")),
                    "thread_top 状态过滤返回了其它状态的线程：" + item);
            }
        }

        Map<String, Object> dump = resultObject(client.call("thread_dump", "{}"), "thread_dump");
        List<Object> dumped = McpJson.arrayField(dump, "threads", "thread_dump");
        require(!dumped.isEmpty(), "thread_dump 未返回任何线程");
        require(dump.containsKey("truncated"), "thread_dump 缺少 truncated");
        Map<String, Object> firstThread = McpJson.object(dumped.get(0), "thread_dump.threads[0]");
        for (String field : new String[] {"id", "name", "state", "stack"}) {
            McpJson.field(firstThread, field, "thread_dump.threads[0]");
        }
        McpJson.arrayField(firstThread, "stack", "thread_dump.threads[0]");
        Map<String, Object> dumpNoMatch = resultObject(client.call("thread_dump", "{\"nameContains\":\"nonexistent-thread-xyz\"}"), "thread_dump 过滤");
        require(McpJson.arrayField(dumpNoMatch, "threads", "thread_dump 过滤").isEmpty(), "thread_dump 名称过滤未生效");

        Map<String, Object> deadlocks = resultObject(client.call("thread_deadlocks", "{}"), "thread_deadlocks");
        McpJson.arrayField(deadlocks, "deadlocked", "thread_deadlocks");
    }

    /**
     * player_lookup 的平台差异契约：Bukkit 系必须给出明细字段（含数值合法的 ping），
     * 代理端必须明确返回 available=false 与原因，而不是伪造一份在线玩家数据。
     *
     * <p>查询一个必然不在线的玩家名：Bukkit 系返回 online=false 且带 ping 字段（可为 null），
     * 代理端没有玩家明细提供者，返回 available=false + reason。</p>
     */
    private static void verifyPlayerLookup(Client client) throws Exception {
        Map<String, Object> lookup = resultObject(client.call("player_lookup", "{\"name\":\"e2e-offline-player\"}"), "player_lookup");
        if (Boolean.FALSE.equals(lookup.get("available"))) {
            McpJson.stringField(lookup, "reason", "player_lookup 平台不支持");
            return;
        }
        McpJson.stringField(lookup, "name", "player_lookup");
        McpJson.stringField(lookup, "uuid", "player_lookup");
        require(!McpJson.booleanField(lookup, "online", "player_lookup"), "不存在的玩家不应被判为在线：" + lookup);
        // ping 是 FR-50 冻结字段：字段必须存在，无法取得时为 null，取得时必须是合法毫秒数
        Object ping = McpJson.field(lookup, "ping", "player_lookup");
        if (ping != null) {
            require(ping instanceof Number, "player_lookup.ping 不是数字：" + ping);
            require(((Number) ping).longValue() >= 0, "player_lookup.ping 为负：" + ping);
        }
        // uuid 参数必须是合法 UUID，否则是 JSON-RPC 错误
        expectToolError(client, "player_lookup", "{\"uuid\":\"not-a-uuid\"}", "player_lookup 未拒绝非法 UUID");
        // 两个参数都不给同样是错误
        expectToolError(client, "player_lookup", "{}", "player_lookup 未拒绝空查询");
    }

    /** 真实日志格式和内容随平台而变，用不会命中的关键字和级别分别检验过滤行为。 */
    private static void verifyLogTailLevel(Client client) throws Exception {
        Map<String, Object> tail = resultObject(client.call("log_tail", "{\"lines\":20}"), "log_tail");
        if (Boolean.FALSE.equals(tail.get("available"))) {
            McpJson.stringField(tail, "reason", "log_tail 不可用");
            return;
        }
        int lineCount = verifyTailPage(tail);
        String absent = "E2E" + UUID.randomUUID().toString().replace("-", "");
        verifyTailPage(resultObject(client.call("log_tail", "{\"lines\":20,\"level\":\"INFO\"}"), "log_tail 级别过滤"));
        for (String filter : new String[] {"keyword", "level"}) {
            String args = "{\"lines\":20,\"" + filter + "\":\"" + absent + "\"}";
            Map<String, Object> empty = resultObject(client.call("log_tail", args), "log_tail " + filter);
            require(verifyTailPage(empty) == 0, "log_tail 未按 " + filter + " 过滤");
        }

        long nextOffset = verifySearchPage(client, "ServerProbe", 0, false);
        require(lineCount == 0 || nextOffset > 0, "log_search 扫描非空日志后游标未前进");
        verifySearchPage(client, "ServerProbe", nextOffset, false);
        verifySearchPage(client, absent, 0, true);
        expectToolError(client, "log_search", "{}", "log_search 未拒绝缺少 keyword 的调用");
    }

    private static int verifyTailPage(Map<String, Object> page) {
        McpJson.stringField(page, "file", "log_tail");
        McpJson.booleanField(page, "truncated", "log_tail");
        McpJson.booleanField(page, "lineNumbersExact", "log_tail");
        List<Object> lines = McpJson.arrayField(page, "lines", "log_tail");
        require(lines.size() <= 20, "log_tail 超过请求行数");
        long previous = 0;
        for (Object item : lines) {
            Map<String, Object> line = McpJson.object(item, "log_tail.lines[]");
            long number = McpJson.numberField(line, "lineNumber", "log_tail.lines[]").longValue();
            require(number > previous, "log_tail 行号必须从正数开始并严格递增");
            McpJson.stringField(line, "text", "log_tail.lines[]");
            previous = number;
        }
        return lines.size();
    }

    private static long verifySearchPage(Client client, String keyword, long sinceOffset, boolean expectEmpty) throws IOException {
        String args = "{\"keyword\":\"" + json(keyword) + "\",\"maxLines\":5,\"sinceOffset\":" + sinceOffset + "}";
        Map<String, Object> page = resultObject(client.call("log_search", args), "log_search");
        McpJson.stringField(page, "file", "log_search");
        McpJson.booleanField(page, "truncated", "log_search");
        long nextOffset = McpJson.numberField(page, "nextOffset", "log_search").longValue();
        require(nextOffset >= sinceOffset, "log_search 游标回退");
        List<Object> hits = McpJson.arrayField(page, "hits", "log_search");
        require(hits.size() <= 5, "log_search 超过请求行数");
        require(!expectEmpty || hits.isEmpty(), "log_search 未按关键字过滤");
        long previous = sinceOffset - 1;
        for (Object item : hits) {
            Map<String, Object> hit = McpJson.object(item, "log_search.hits[]");
            long offset = McpJson.numberField(hit, "offset", "log_search.hits[]").longValue();
            require(offset > previous && offset < nextOffset, "log_search 命中偏移未递增或越过本页范围");
            McpJson.stringField(hit, "text", "log_search.hits[]");
            previous = offset;
        }
        return nextOffset;
    }

    /**
     * 网络取证逐字段契约：状态字段齐全，查询页字段与游标语义符合 docs/MCP.md。
     *
     * <p>本验收环境不注入流量，因此只要求"空页也必须是结构化空页"，并在有记录时逐条校验冻结字段。</p>
     */
    private static void verifyForensics(Client client) throws Exception {
        Map<String, Object> status = resultObject(client.call("network_forensics_status", "{}"), "network_forensics_status");
        require(status.containsKey("available"), "network_forensics_status 缺少 available");
        require(McpJson.numberField(status, "droppedRecords", "network_forensics_status").longValue() >= 0, "droppedRecords 为负");
        if (Boolean.FALSE.equals(status.get("available"))) {
            require(status.get("unavailableReason") instanceof String, "network_forensics_status 不可用时缺少原因：" + status);
        }

        Map<String, Object> page = resultObject(
            client.call("network_forensics_query", "{\"sinceMs\":0,\"untilMs\":9999999999999,\"limit\":5}"),
            "network_forensics_query");
        List<Object> records = McpJson.arrayField(page, "records", "network_forensics_query");
        require(McpJson.numberField(page, "count", "network_forensics_query").intValue() == records.size(), "network_forensics_query.count 与本页记录数不一致");
        boolean hasNext = McpJson.booleanField(page, "hasNextPage", "network_forensics_query");
        require(page.containsKey("nextCursorCapturedAtMs") && page.containsKey("nextCursorId"), "network_forensics_query 缺少游标字段");
        if (!hasNext) {
            require(page.get("nextCursorCapturedAtMs") == null && page.get("nextCursorId") == null, "无下一页时游标必须为 null：" + page);
        }
        long previousCapturedAt = Long.MAX_VALUE;
        for (Object item : records) {
            Map<String, Object> record = McpJson.object(item, "network_forensics_query.records[]");
            for (String field : new String[] {"id", "capturedAtMs", "direction", "playerUuid", "playerName", "ip", "packetType",
                "channel", "length", "sha256", "payloadBase64", "payloadSaved", "payloadTruncated"}) {
                require(record.containsKey(field), "取证记录缺少冻结字段 " + field + "：" + record);
            }
            long capturedAt = McpJson.numberField(record, "capturedAtMs", "取证记录").longValue();
            require(capturedAt <= previousCapturedAt, "取证记录未按捕获时间倒序：" + capturedAt + " 出现在 " + previousCapturedAt + " 之后");
            previousCapturedAt = capturedAt;
            McpJson.numberField(record, "length", "取证记录");
        }
        // 非法参数必须被拒绝（sinceMs/untilMs 是防全表扫描的必填项）
        expectToolError(client, "network_forensics_query", "{\"limit\":5}", "network_forensics_query 未拒绝缺少时间范围的查询");
    }

    /** 请求统一使用数字 id 1。错误信息只指出字段名，避免把返回的日志正文写入验收报告。 */
    private static Map<String, Object> rpcEnvelope(String response, String description) {
        Map<String, Object> envelope = McpJson.object(McpJson.parse(response), description + " 响应");
        require("2.0".equals(envelope.get("jsonrpc")), description + " JSON-RPC 版本错误");
        require(Long.valueOf(1).equals(envelope.get("id")), description + " JSON-RPC 响应 id 不符");
        require(envelope.containsKey("result") != envelope.containsKey("error"), description + " 应只返回 result 或 error");
        return envelope;
    }

    private static Map<String, Object> rpcResult(String response, String description) {
        return McpJson.objectField(rpcEnvelope(response, description), "result", description + " 响应");
    }

    /** 参数无效应返回 JSON-RPC INVALID_PARAMS，其他失败无法证明参数校验生效。 */
    private static void expectToolError(Client client, String tool, String arguments, String message) throws Exception {
        Map<String, Object> response = rpcEnvelope(client.call(tool, arguments), tool);
        Map<String, Object> error = McpJson.objectField(response, "error", tool + " 响应");
        require(Long.valueOf(-32602).equals(error.get("code")), message);
        McpJson.stringField(error, "message", tool + " 错误响应");
    }

    /** 解析 tools/call 响应：result.content[0].text 必须是可解析的 JSON 对象。 */
    private static Map<String, Object> resultObject(String response, String description) {
        Map<String, Object> result = rpcResult(response, description);
        List<Object> content = McpJson.arrayField(result, "content", description + " 响应.result");
        require(!content.isEmpty(), description + " 响应 content 为空");
        Map<String, Object> block = McpJson.object(content.get(0), description + " 响应.content[0]");
        require("text".equals(McpJson.stringField(block, "type", description + " 响应.content[0]")), description + " 响应 content 类型不是 text");
        return McpJson.object(McpJson.parse(McpJson.stringField(block, "text", description + " 响应.content[0]")), description + " 工具结果");
    }

    private static int port() {
        String value = System.getenv(PORT_ENV);
        try {
            return Integer.parseInt(value);
        } catch (Exception ignored) {
            throw new IllegalStateException("缺少有效的 " + PORT_ENV);
        }
    }

    private static String failureMessage(Exception exception) {
        String message = exception == null ? "未知错误" : exception.getMessage();
        return exception == null ? message : exception.getClass().getSimpleName() + "：" + (message == null ? "未知错误" : message);
    }

    private static void writeResult(File result, boolean passed, String message) {
        try {
            File parent = result.getParentFile();
            if (parent != null) parent.mkdirs();
            Properties properties = new Properties();
            properties.setProperty("status", passed ? "PASS" : "FAIL");
            properties.setProperty("message", message);
            File temporary = new File(result.getPath() + ".tmp");
            OutputStream stream = Files.newOutputStream(temporary.toPath());
            try {
                properties.store(stream, " MCP 真实验收结果");
            } finally {
                stream.close();
            }
            Files.move(temporary.toPath(), result.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException exception) {
            throw new IllegalStateException("无法写入 验收结果文件", exception);
        }
    }

    private static String json(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    /** 现代运行时的结构化命令断言由 Bukkit harness 提供其本地目标方法。 */
    public interface ModernArthasProbe {
        void verify(Client client) throws Exception;
    }

    /** Java8 兼容的最小 JSON-RPC client；不依赖测试库或上游 MCP SDK。 */
    public static final class Client {
        private final int port;

        public Client(int port) {
            this.port = port;
        }

        public String request(String method, String params) throws IOException {
            return post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}");
        }

        public String call(String name, String arguments) throws IOException {
            return request("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}");
        }

        public String task(String name, String arguments) throws Exception {
            String response = call(name, arguments);
            String plain = response.replace("\\", "");
            java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\"taskId\"\\s*:\\s*\"([^\"]+)\"").matcher(plain);
            if (!matcher.find()) throw new IllegalStateException(name + "未返回 taskId：" + limit(response));
            return matcher.group(1);
        }

        public String awaitSuccess(String taskId, String operation) throws Exception {
            String status = "";
            // 首次启用 JFR 需初始化 JVM 录制模块，导出还要等待异步写盘。
            int attempts = operation.startsWith("jfr_") ? 300 : 50;
            for (int attempt = 0; attempt < attempts; attempt++) {
                Thread.sleep(100L);
                status = call("arthas_task_status", "{\"taskId\":\"" + json(taskId) + "\"}");
                if (status.contains("SUCCEEDED")) return call("arthas_task_output", "{\"taskId\":\"" + json(taskId) + "\"}");
                if (status.contains("FAILED") || status.contains("CANCELLED") || status.contains("TIMED_OUT")) {
                    // 终态失败时一并取回任务输出：输出非空说明命令已捕获到目标调用（卡在完成通知），
                    // 输出为空则说明调用根本没落到增强后的方法上——两者根因完全不同，必须能分辨
                    throw new IllegalStateException(
                        "Arthas " + operation + " 执行失败：" + limit(status)
                            + " 任务输出：" + limit(call("arthas_task_output", "{\"taskId\":\"" + json(taskId) + "\"}"))
                    );
                }
            }
            call("arthas_task_cancel", "{\"taskId\":\"" + json(taskId) + "\"}");
            throw new IllegalStateException("Arthas " + operation + "未在限定时间完成：" + limit(status));
        }

        private String post(String body) throws IOException {
            HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/mcp").openConnection();
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(2_000);
            connection.setReadTimeout(5_000);
            connection.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            OutputStream output = connection.getOutputStream();
            try {
                output.write(bytes);
            } finally {
                output.close();
            }
            int code = connection.getResponseCode();
            InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String response = read(input);
            connection.disconnect();
            if (code != 200) throw new IOException("MCP HTTP 状态=" + code);
            return response;
        }

        private static String read(InputStream input) throws IOException {
            if (input == null) return "";
            try {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int count; (count = input.read(buffer)) >= 0; ) output.write(buffer, 0, count);
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                input.close();
            }
        }
    }

    private static String limit(String value) {
        return value.length() <= 512 ? value : value.substring(0, 512);
    }
}
