import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * 离线读取 JFR 指定窗口，分别报告 G1 年轻代暂停、重新标记和类卸载。
 * 仅输出时间和数值。完整并发周期不等于停顿，子阶段和安全点也不能叠加到暂停总数中。
 */
public final class GcWindow {
    private record Pause(int id, String phase, Instant start, Instant end) {}
    private record Cpu(long user, long system, long real) {
        String columns() {
            return String.format(Locale.ROOT, "%.3f,%.3f,%.3f", user / 1e6, system / 1e6, real / 1e6);
        }
    }
    private record Classes(long loaded, long unloaded) {}

    private final List<Pause> pauses = new ArrayList<>();
    private final Map<Integer, List<Pause>> unloading = new HashMap<>();
    private final Map<Integer, String> youngTypes = new HashMap<>();
    private final Map<Integer, Cpu> cpu = new HashMap<>();
    private final Map<Integer, String> collectors = new HashMap<>();
    private final Map<Integer, Long> before = new HashMap<>();
    private final Map<Integer, Long> after = new HashMap<>();
    private final Map<Long, Instant> starts = new HashMap<>();
    private final Map<Long, Instant> ends = new HashMap<>();
    private final java.util.TreeMap<Instant, Classes> classes = new java.util.TreeMap<>();
    private int losses;

    private void read(Path path) throws IOException {
        try (RecordingFile file = new RecordingFile(path)) {
            while (file.hasMoreEvents()) {
                RecordedEvent event = file.readEvent();
                Instant at = event.getStartTime();
                switch (event.getEventType().getName()) {
                    case "jdk.GarbageCollection" -> collectors.put(event.getInt("gcId"), event.getString("name"));
                    case "jdk.G1GarbageCollection" -> youngTypes.put(event.getInt("gcId"), event.getString("type"));
                    case "jdk.GCCPUTime" -> cpu.put(event.getInt("gcId"), new Cpu(
                        event.getDuration("userTime").toNanos(), event.getDuration("systemTime").toNanos(),
                        event.getDuration("realTime").toNanos()));
                    case "jdk.GCPhasePause" -> pauses.add(phase(event));
                    case "jdk.GCPhasePauseLevel1", "jdk.GCPhasePauseLevel2" -> {
                        if ("Class Unloading".equals(event.getString("name"))) {
                            unloading.computeIfAbsent(event.getInt("gcId"), ignored -> new ArrayList<>()).add(phase(event));
                        }
                    }
                    case "jdk.GCHeapSummary" -> {
                        Map<Integer, Long> values = "Before GC".equals(event.getString("when")) ? before : after;
                        values.put(event.getInt("gcId"), event.getLong("heapUsed"));
                    }
                    case "jdk.SafepointBegin" -> starts.put(event.getLong("safepointId"), at);
                    case "jdk.SafepointEnd" -> ends.put(event.getLong("safepointId"), event.getEndTime());
                    case "jdk.ClassLoadingStatistics" -> classes.put(at,
                        new Classes(event.getLong("loadedClassCount"), event.getLong("unloadedClassCount")));
                    case "jdk.DataLoss" -> losses++;
                    default -> { }
                }
            }
        }
    }

    private static Pause phase(RecordedEvent event) {
        return new Pause(event.getInt("gcId"), event.getString("name"), event.getStartTime(), event.getEndTime());
    }

    private static double millis(Instant start, Instant end) {
        return Duration.between(start, end).toNanos() / 1_000_000.0;
    }

    private static String heap(Map<Integer, Long> values, int id) {
        Long bytes = values.get(id);
        return bytes == null ? "" : Long.toString(bytes);
    }

    private void print(Instant from, Instant until) {
        var sample = classes.subMap(from, true, until, false);
        if (sample.size() >= 2) {
            var first = sample.firstEntry().getValue();
            var last = sample.lastEntry().getValue();
            System.err.printf("类加载增量 %d，卸载增量 %d%n", last.loaded - first.loaded, last.unloaded - first.unloaded);
        } else {
            System.err.println("窗口内类统计不足，不能判断卸载数量");
        }
        // JFR 的不同线程缓冲不保证按事件起止顺序写出，必须读完再按编号配对。
        var safe = starts.entrySet().stream()
            .filter(e -> !e.getValue().isBefore(from) && e.getValue().isBefore(until) && ends.containsKey(e.getKey()))
            .mapToDouble(e -> millis(e.getValue(), ends.get(e.getKey()))).summaryStatistics();
        System.err.printf(Locale.ROOT, "已配对安全点 %d，最长 %.3f ms，整份录制的数据丢失事件 %d%n",
            safe.getCount(), safe.getCount() == 0 ? Double.NaN : safe.getMax(), losses);
        System.out.println("start_ms,gc_id,phase,pause_ms,class_unloading_ms,heap_before_bytes,heap_after_bytes,young_type,user_ms,system_ms,real_ms");
        pauses.sort(Comparator.comparing(Pause::start));
        for (Pause p : pauses) {
            if (p.start.isBefore(from) || !p.start.isBefore(until)) continue;
            boolean young = "G1New".equals(collectors.get(p.id));
            String name = young ? "young" : p.phase.contains("Remark") ? "remark" : "other";
            var child = unloading.getOrDefault(p.id, List.of()).stream()
                .filter(c -> !c.start.isBefore(p.start) && !c.end.isAfter(p.end))
                .mapToDouble(c -> millis(c.start, c.end)).max();
            // G1Old 的堆快照跨越并发周期，不能拿它们计算单次 Remark 的回收量。
            Cpu times = young ? cpu.get(p.id) : null;
            String type = young ? youngTypes.getOrDefault(p.id, "") : "";
            System.out.printf(Locale.ROOT, "%d,%d,%s,%.3f,%s,%s,%s,%s,%s%n",
                p.start.toEpochMilli(), p.id, name, millis(p.start, p.end),
                child.isPresent() ? String.format(Locale.ROOT, "%.3f", child.getAsDouble()) : "",
                young ? heap(before, p.id) : "", young ? heap(after, p.id) : "",
                type, times == null ? ",," : times.columns());
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("用法：GcWindow 录制文件 起始毫秒 结束毫秒");
        Instant from = Instant.ofEpochMilli(Long.parseLong(args[1]));
        Instant until = Instant.ofEpochMilli(Long.parseLong(args[2]));
        if (!until.isAfter(from)) throw new IllegalArgumentException("结束时间须晚于起始时间");
        GcWindow report = new GcWindow();
        report.read(Path.of(args[0]));
        report.print(from, until);
    }
}
