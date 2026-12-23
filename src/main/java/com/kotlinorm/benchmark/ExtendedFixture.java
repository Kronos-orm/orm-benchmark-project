package com.kotlinorm.benchmark;

import com.kotlinorm.ChildRow;
import com.kotlinorm.ParentGraph;
import com.kotlinorm.ParentRow;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/** Common relational fixture. All seeding, resetting and content checks run outside the timed operation. */
public final class ExtendedFixture {
    private ExtendedFixture() {}

    /**
     * Recreate only the extended experiment tables. Generate all keys in the database to avoid
     * 50,000 setup round trips per fork. Neither table relies on auto-increment or an ORM schema.
     */
    public static void seed(DataSource source) throws SQLException {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS bench_child");
            s.execute("DROP TABLE IF EXISTS bench_parent");
            String options = DataSourceHelper.POSTGRES ? "" : " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin";
            s.execute("CREATE TABLE bench_parent (id INT PRIMARY KEY, name VARCHAR(80) NOT NULL)" + options);
            s.execute("CREATE TABLE bench_child (id INT PRIMARY KEY, parent_id INT NOT NULL, name VARCHAR(80) NOT NULL)" + options);
            s.execute("CREATE INDEX bench_child_parent_idx ON bench_child(parent_id)");
            // Build the complete 1..10000 range from four independent decimal digits.
            s.executeUpdate("""
                INSERT INTO bench_parent (id, name)
                WITH digits(n) AS (
                    SELECT 0 UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
                    UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9
                )
                SELECT k, CONCAT('p',k) FROM (
                    SELECT 1 + a.n + 10*b.n + 100*c.n + 1000*d.n AS k
                    FROM digits a CROSS JOIN digits b CROSS JOIN digits c CROSS JOIN digits d
                ) ids ORDER BY k
                """);
            s.executeUpdate("""
                INSERT INTO bench_child (id, parent_id, name)
                SELECT (p.id-1)*4+j, p.id, CONCAT('c',(p.id-1)*4+j)
                FROM bench_parent p CROSS JOIN (SELECT 1 j UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) seq
                ORDER BY p.id, j
                """);
            // Keep plan selection stable between the first and last adapters.
            if (DataSourceHelper.POSTGRES) {
                s.execute("ANALYZE bench_parent");
                s.execute("ANALYZE bench_child");
            }
            verifyBase(s);
        }
    }

    public static List<ParentRow> writes() {
        return IntStream.rangeClosed(10001, 10100).mapToObj(id -> new ParentRow(id, "p" + id)).toList();
    }

    /** Rebuild the write interval only. Unexpected rows outside it are retained for verification. */
    public static void reset(DataSource source, String op) throws SQLException {
        boolean fill = switch (op) {
            case "batch" -> false;
            case "update", "delete" -> true;
            default -> throw new IllegalArgumentException("Unknown write operation");
        };
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM bench_parent WHERE id BETWEEN 10001 AND 10100");
            if (fill) {
                int count = s.executeUpdate("INSERT INTO bench_parent (id,name) SELECT id+10000, CONCAT('p',id+10000) FROM bench_parent WHERE id BETWEEN 1 AND 100");
                if (count != 100) throw new IllegalStateException("Incomplete write setup");
            }
        }
    }

    /**
     * Primary-key uniqueness plus exact counts and value checks prove every base ID occurs once.
     * Check names byte-for-byte so collation and trailing-space rules cannot hide changes.
     */
    private static void verifyBase(Statement s) throws SQLException {
        // PostgreSQL's C collation compares bytes and preserves trailing spaces on VARCHAR.
        String mismatch = DataSourceHelper.POSTGRES
            ? "name COLLATE \"C\" <> CONCAT('%s',id)"
            : "CAST(name AS BINARY) <> CAST(CONCAT('%s',id) AS BINARY)";
        try (ResultSet rs = s.executeQuery("""
                SELECT COUNT(*), SUM(CASE WHEN id NOT BETWEEN 1 AND 10000 OR %s THEN 1 ELSE 0 END)
                FROM bench_parent WHERE id NOT BETWEEN 10001 AND 10100
                """.formatted(mismatch.formatted("p")))) {
            if (!rs.next() || rs.getInt(1) != 10000 || rs.getInt(2) != 0)
                throw new IllegalStateException("Parent fixture changed");
        }
        try (ResultSet rs = s.executeQuery("""
                SELECT COUNT(*), SUM(CASE WHEN id NOT BETWEEN 1 AND 40000 OR parent_id <> FLOOR((id-1)/4)+1
                  OR %s THEN 1 ELSE 0 END) FROM bench_child
                """.formatted(mismatch.formatted("c")))) {
            if (!rs.next() || rs.getInt(1) != 40000 || rs.getInt(2) != 0)
                throw new IllegalStateException("Child fixture changed");
        }
    }

    /** Check committed state on a new connection, including untouched parents and children. */
    public static void verify(DataSource source, String op) throws SQLException {
        int last = switch (op) {
            case "batch", "update" -> 10100;
            case "delete" -> 10000;
            default -> throw new IllegalArgumentException("Unknown write operation");
        };
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            verifyBase(s);
            try (ResultSet rs = s.executeQuery("SELECT id,name FROM bench_parent WHERE id BETWEEN 10001 AND 10100 ORDER BY id")) {
                for (int id = 10001; id <= last; id++) {
                    String name = op.equals("update") ? "changed" : "p" + id;
                    if (!rs.next() || rs.getInt(1) != id || !name.equals(rs.getString(2)))
                        throw new IllegalStateException("Unexpected parent at " + id);
                }
                if (rs.next()) throw new IllegalStateException("Unexpected extra parent");
            }
        }
    }

    /** Compare the complete ordered graph or page. Never sort or normalize the adapter result. */
    public static void checkRead(String op, Object result) {
        boolean graph = switch (op) {
            case "page", "seek" -> false;
            case "join", "load" -> true;
            default -> throw new IllegalArgumentException("Unknown read operation");
        };
        List<Object> expected = new ArrayList<>(100);
        for (int id = 9001; id <= 9100; id++) {
            ParentRow parent = new ParentRow(id, "p" + id);
            if (!graph) {
                expected.add(parent);
                continue;
            }
            List<ChildRow> children = new ArrayList<>(4);
            for (int j = 1; j <= 4; j++) {
                int child = (id - 1) * 4 + j;
                children.add(new ChildRow(child, id, "c" + child));
            }
            expected.add(new ParentGraph(parent, children));
        }
        if (!expected.equals(result)) throw new IllegalStateException("Unexpected ordered result for " + op);
    }
}
