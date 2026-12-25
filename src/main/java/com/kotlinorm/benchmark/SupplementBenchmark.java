package com.kotlinorm.benchmark;

import com.alibaba.druid.pool.DruidDataSource;
import com.kotlinorm.ChildCount;
import com.kotlinorm.ExtendedExecutor;
import com.kotlinorm.GroupedProjectionPreflight;
import com.kotlinorm.ParentRow;
import org.openjdk.jmh.annotations.*;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Additional single-reader cases. No changes to the original measurements or their setup. */
@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class SupplementBenchmark {
    @Param({"Jdbc", "Kronos", "Jpa", "Jimmer", "Ktorm", "Mybatis", "Exposed"}) public String orm;
    @Param({"lookupHit", "lookupMiss", "in10", "in100", "firstFiltered", "filteredPage", "countChildren", "grouped"})
    public String op;
    private DruidDataSource pool;
    private ExtendedExecutor executor;
    private static final List<Integer> TEN = keys(10);
    private static final List<Integer> HUNDRED = keys(100);

    /** Unsorted, non-contiguous keys with one miss, constructed outside the timed path. */
    private static List<Integer> keys(int width) {
        return IntStream.range(0, width).map(i -> i == 0 ? 20001 : 9001 - i * 73).boxed().toList();
    }

    @Setup public void open() throws Exception {
        pool = DataSourceHelper.openPool();
        executor = ExtendedBenchmark.create(orm);
        executor.init(pool);
        check(op, read());
    }

    @TearDown public void close() throws Exception {
        try { executor.close(); } finally { pool.close(); }
    }

    /** The whole database call and production of the common return shape are timed. */
    @Benchmark public Object read() {
        return switch (op) {
            case "lookupHit" -> executor.byId(9001);
            case "lookupMiss" -> executor.byId(20001);
            case "in10" -> executor.byIds(TEN);
            case "in100" -> executor.byIds(HUNDRED);
            case "firstFiltered" -> executor.filtered(8001, 9001, 0, 1);
            case "filteredPage" -> executor.filtered(8001, 9001, 50, 100);
            case "countChildren" -> executor.countChildren(9001, 9101);
            case "grouped" -> executor.grouped(9001, 9101);
            default -> throw new IllegalArgumentException(op);
        };
    }

    private static ParentRow parent(int id) { return new ParentRow(id, "p" + id); }

    /** Derive expectations solely from the seed, including ordering, missing keys and count width. */
    private static void check(String op, Object actual) {
        Object expected = switch (op) {
            case "lookupHit" -> parent(9001);
            case "lookupMiss" -> null;
            case "in10", "in100" -> (op.equals("in10") ? TEN : HUNDRED).stream()
                .filter(i -> i <= 10000).sorted().map(SupplementBenchmark::parent).toList();
            case "firstFiltered" -> List.of(parent(9000));
            case "filteredPage" -> IntStream.range(0, 100).mapToObj(i -> parent(8950 - i)).toList();
            case "countChildren" -> 400L;
            case "grouped" -> IntStream.range(9001, 9101).mapToObj(i -> new ChildCount(i, 4L)).toList();
            default -> throw new IllegalArgumentException(op);
        };
        if (!Objects.equals(expected, actual)) throw new AssertionError("Result mismatch: " + op);
    }

    /** Reject result caches, extra round trips and client-side grouping before starting JMH. */
    private static void verifySql(String op, SqlAudit audit) {
        var calls = audit.snapshot().stream().filter(e -> e.get("kind").toString().startsWith("execute")).toList();
        if (calls.size() != 1 || audit.liveConnections() != 0) throw new AssertionError("SQL count or leak: " + op);
        String sql = calls.get(0).get("sql").toString().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        boolean valid = switch (op) {
            case "lookupHit", "lookupMiss" -> sql.contains(" where ");
            case "seek" -> sql.contains(" where ") && sql.contains(">") && sql.contains(" order by ")
                    && (sql.contains(" limit ") || sql.contains(" fetch "));
            case "in10", "in100" -> sql.contains(" in ") || sql.contains(" in(") || sql.contains("any(");
            case "firstFiltered", "filteredPage" -> sql.contains(" desc") && (sql.contains(" limit ") || sql.contains(" fetch "));
            case "countChildren" -> sql.contains("count(");
            case "grouped" -> sql.contains("count(") && sql.contains(" group by ") && sql.contains(" order by ");
            default -> false;
        };
        if (!valid) throw new AssertionError("Server-side operation missing: " + op);
    }

    /**
     * Revisit warmed call sites with different values and cardinalities. A second
     * identical call catches cached results but cannot detect stale parameter slots.
     * Keep these extra queries in the audit process so every JMH fork has the same setup.
     */
    private static void checkRebinding(ExtendedExecutor adapter, SqlAudit audit) {
        // Return to the original width after a narrower shape at the same adapter call site.
        for (var ids : List.of(HUNDRED, List.of(73, 15), HUNDRED)) {
            audit.reset();
            var rows = adapter.byIds(ids);
            var expected = ids.stream().filter(id -> id <= 10000).sorted().map(SupplementBenchmark::parent).toList();
            if (!rows.equals(expected)) throw new AssertionError("IN rebinding");
            verifySql("in100", audit);
        }

        // Change both cursor and page size. An offset-based substitute fails the SQL check.
        audit.reset();
        if (!adapter.seek(9998, 3).equals(List.of(parent(9999), parent(10000))))
            throw new AssertionError("Cursor must be exclusive");
        verifySql("seek", audit);
        audit.reset();
        if (!adapter.seek(10000, 1).isEmpty()) throw new AssertionError("Past last cursor");
        verifySql("seek", audit);

        audit.reset();
        if (!adapter.filtered(42, 42, 0, 1).isEmpty()) throw new AssertionError("Empty first row");
        verifySql("firstFiltered", audit);

        audit.reset();
        // Both range endpoints, the offset and the limit differ from the timed page.
        var page = adapter.filtered(21, 26, 1, 2);
        if (!page.equals(List.of(parent(24), parent(23)))) throw new AssertionError("Page rebinding");
        verifySql("filteredPage", audit);

        audit.reset();
        if (adapter.countChildren(27, 27) != 0L) throw new AssertionError("Empty count");
        verifySql("countChildren", audit);

        audit.reset();
        var groups = adapter.grouped(42, 44);
        if (!groups.equals(List.of(new ChildCount(42, 4L), new ChildCount(43, 4L))))
            throw new AssertionError("Grouped rebinding");
        verifySql("grouped", audit);
    }

    /** Audit each operation twice to detect an accidental warmed result cache. */
    public static void main(String[] args) throws Exception {
        var trial = new SupplementBenchmark();
        try (var source = DataSourceHelper.openPool(); var adapter = ExtendedBenchmark.create(args[0])) {
            var audit = new SqlAudit(source);
            trial.executor = adapter;
            adapter.init(audit);
            for (String op : SupplementBenchmark.class.getField("op").getAnnotation(Param.class).value()) {
                trial.op = op;
                for (int i = 0; i < 2; i++) {
                    audit.reset();
                    check(op, trial.read());
                    verifySql(op, audit);
                }
                System.out.println("AUDIT " + op + " 1 0 0");
            }
            checkRebinding(adapter, audit);
            // Run the two-path comparison only in this independent validation process.
            if (adapter instanceof GroupedProjectionPreflight preflight) {
                audit.reset();
                preflight.verifyGroupedProjection(9001, 9101);
                audit.reset();
                preflight.verifyNullableAggregate();
                audit.reset();
                preflight.verifyRangeRollback();
                var events = audit.snapshot();
                if (events.stream().filter(e -> "connection.rollback".equals(e.get("kind"))).count() != 1
                        || events.stream().anyMatch(e -> "connection.commit".equals(e.get("kind"))))
                    throw new AssertionError("Expected one rollback and no commit");
            }
            if (audit.liveConnections() != 0) throw new AssertionError("Projection preflight leaked a connection");
        }
    }
}
