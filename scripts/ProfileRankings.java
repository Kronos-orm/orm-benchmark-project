import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Read JFR on the runner only. Never print raw event fields, command lines, thread names or paths. */
class ProfileRankings {
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9_.$<>;\\[\\]-]{1,200}");
    private final Map<String, Long> cpu = new HashMap<>();
    private final Map<String, Long> classes = new HashMap<>();
    private final Map<String, Long> sites = new HashMap<>();
    private final Map<String, Long> compilation = new HashMap<>(), locks = new HashMap<>();
    private int allocations;
    private final Map<String, Long> waits = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();

    public static void main(String[] args) throws IOException {
        StringBuilder report = new StringBuilder();
        for (int i = 1; i < args.length; i += 3) {
            ProfileRankings ranks = new ProfileRankings();
            ranks.collect(Path.of(args[i]), args[i + 2]);
            ranks.render(report, args[i + 1]);
        }
        Files.writeString(Path.of(args[0]), report);
    }

    /** Dynamic classes may contain a process address after a slash. Drop it before grouping. */
    private static String symbol(String name) {
        int slash = name.indexOf('/');
        String clean = slash < 0 ? name : name.substring(0, slash);
        return SYMBOL.matcher(clean).matches() ? clean : "[other]";
    }

    /** Stop at the exact benchmark entry so fixture setup, verification and JMH threads cannot rank. */
    private static List<String> stack(RecordedEvent event, String target) {
        List<String> frames = new ArrayList<>();
        if (event.getStackTrace() == null) return List.of();
        for (RecordedFrame frame : event.getStackTrace().getFrames()) {
            if (!frame.isJavaFrame()) continue;
            var method = frame.getMethod();
            String name = method.getType().getName() + "." + method.getName();
            if (name.equals(target)) return frames.isEmpty() ? List.of(target) : frames;
            frames.add(symbol(name));
        }
        return List.of();
    }

    /** Include the nearest ORM caller even if the top frames belong to the driver or JDK. */
    private static String site(List<String> frames) {
        List<String> path = new ArrayList<>(frames.subList(0, Math.min(frames.size(), 5)));
        if (path.stream().noneMatch(name -> name.startsWith("com.kotlinorm."))) {
            frames.stream().filter(name -> name.startsWith("com.kotlinorm.")).findFirst()
                .ifPresent(name -> path.add("... " + name));
        }
        return String.join(" <- ", path);
    }

    /** Weight allocations by sampled bytes. The number of allocation events is not an object count. */
    private void collect(Path recording, String target) throws IOException {
        try (RecordingFile input = new RecordingFile(recording)) {
            while (input.hasMoreEvents()) {
                RecordedEvent event = input.readEvent();
                String type = event.getEventType().getName();
                if(type.equals("jdk.Compilation")) {
                    jdk.jfr.consumer.RecordedMethod method=event.getValue("method");
                    if(method!=null && method.getType().getName().startsWith("com.kotlinorm."))
                        compilation.merge(symbol(method.getType().getName())+"."+symbol(method.getName()),event.getDuration().toNanos(),Long::sum);
                    continue;
                }
                if(type.equals("jdk.ThreadPark") || type.equals("jdk.JavaMonitorEnter")){
                    var path=stack(event,target);
                    if (!path.isEmpty()) {
                        // Name the closest library frame rather than grouping every park under Unsafe.
                        String owner = path.stream().filter(name -> name.startsWith("com.alibaba.druid.")
                            || name.startsWith("org.postgresql.") || name.startsWith("com.mysql.")
                            || name.startsWith("com.kotlinorm.") || name.startsWith("org.ktorm."))
                            .findFirst().orElse("other");
                        locks.merge(owner + " / " + path.get(0),event.getDuration().toNanos(),Long::sum);
                    }
                    continue;
                }
                if (!type.equals("jdk.SocketRead") && !type.equals("jdk.ExecutionSample") && !type.equals("jdk.ObjectAllocationSample")) continue;
                List<String> frames = stack(event, target);
                if (frames.isEmpty()) continue;
                if (type.equals("jdk.SocketRead")) {
                    // Only aggregate elapsed time and operation kind, never endpoints or payload.
                    String phase = frames.stream().anyMatch(n -> n.endsWith(".commit")) ? "commit"
                            : frames.stream().anyMatch(n -> n.contains(".executeUpdate") || n.contains(".executeInternal")) ? "execute" : "other";
                    waits.merge(phase, event.getDuration().toNanos(), Long::sum);
                    counts.merge(phase, 1, Integer::sum);
                } else if (type.equals("jdk.ExecutionSample")) {
                    cpu.merge(site(frames), 1L, Long::sum);
                } else {
                    long bytes = event.getLong("weight");
                    classes.merge(symbol(event.getClass("objectClass").getName()), bytes, Long::sum);
                    sites.merge(site(frames), bytes, Long::sum);
                    allocations++;
                }
            }
        }
    }

    /** Percentages use all matching samples as the denominator, including entries below the cutoff. */
    private static void ranking(StringBuilder out, String title, Map<String, Long> rows) {
        long total = rows.values().stream().mapToLong(Long::longValue).sum();
        if (total <= 0) throw new IllegalStateException("Missing samples for " + title);
        out.append("### ").append(title).append(" (").append(total).append(" total)\n\n");
        rows.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
            .limit(20)
            .forEach(row -> out.append(String.format(Locale.ROOT, "- %.2f%% (%d) `%s`%n",
                100.0 * row.getValue() / total, row.getValue(), row.getKey())));
        out.append('\n');
    }

    private void render(StringBuilder out, String label) {
        out.append("## ").append(label).append(" · ").append(allocations).append(" allocation samples\n\n");
        if (!waits.isEmpty()) {
            out.append("Socket reads (ns) ").append(waits).append(" counts ").append(counts).append("\n");
        }
        if(!locks.isEmpty()) ranking(out,"Contention ns",locks);
        if(!compilation.isEmpty()) ranking(out,"Compilation ns",compilation);
        ranking(out, "CPU samples", cpu);
        ranking(out, "Estimated bytes by class", classes);
        ranking(out, "Estimated bytes by stack", sites);
    }
}
