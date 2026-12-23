package com.kotlinorm.benchmark;

import com.alibaba.druid.pool.DruidDataSource;
import com.kotlinorm.ChildCount;
import com.kotlinorm.ExtendedExecutor;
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
    @Param({"Jdbc", "Kronos", "Jpa", "Jimmer", "Ktorm", "Mybatis"}) public String orm;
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
            case "in10", "in100" -> sql.contains(" in ") || sql.contains(" in(") || sql.contains("any(");
            case "firstFiltered", "filteredPage" -> sql.contains(" desc") && (sql.contains(" limit ") || sql.contains(" fetch "));
            case "countChildren" -> sql.contains("count(");
            case "grouped" -> sql.contains("count(") && sql.contains(" group by ") && sql.contains(" order by ");
            default -> false;
        };
        if (!valid) throw new AssertionError("Server-side operation missing: " + op);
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
        }
    }
}
