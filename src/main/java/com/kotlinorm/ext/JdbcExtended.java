package com.kotlinorm.ext;

import com.kotlinorm.ChildRow;
import com.kotlinorm.ChildCount;
import com.kotlinorm.ExtendedExecutor;
import com.kotlinorm.ParentGraph;
import com.kotlinorm.ParentRow;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;

/** One JDBC adapter per worker. The harness owns the shared pool and checks the materialized results. */
public final class JdbcExtended implements ExtendedExecutor {
    private static final String RANGE = " WHERE id >= ? AND id < ?";
    private static final String PARENTS = "SELECT id, name FROM bench_parent";
    private DataSource source;
    private List<ParentRow> inserts = List.of();

    @Override public void init(DataSource source) { this.source = source; }
    @Override public void close() { inserts = List.of(); }

    @FunctionalInterface
    private interface Operation<T> {
        T execute(Connection connection) throws SQLException;
    }

    /** Both queries of a graph load use the same connection. No connection survives a terminal operation. */
    private <T> T withConnection(Operation<T> operation) {
        try (Connection connection = source.getConnection()) {
            return operation.execute(connection);
        } catch (SQLException failure) {
            throw new IllegalStateException("JDBC operation failed", failure);
        }
    }

    /** Keep binding, execution and the single durable commit inside the timed call.
     * Closing the logical pooled connection releases the transaction's resources.
     * Preserve the original error if the driver cannot roll back after a failure.
     */
    private int write(Operation<Integer> operation) {
        return withConnection(connection -> {
            connection.setAutoCommit(false);
            try {
                int affected = operation.execute(connection);
                connection.commit();
                return affected;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        });
    }

    /** Read the full ordered result before returning the connection, using positional typed access. */
    private static List<ParentRow> parents(Connection connection, String sql, int a, int b) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, a);
            ps.setInt(2, b);
            try (ResultSet rs = ps.executeQuery()) {
                List<ParentRow> rows = new ArrayList<>();
                while (rs.next()) rows.add(new ParentRow(rs.getInt(1), rs.getString(2)));
                return rows;
            }
        }
    }

    /** A primary-key miss must still execute the statement and close the empty result. */
    @Override public ParentRow byId(int id) {
        return withConnection(c -> {
            try (var ps = c.prepareStatement(PARENTS + " WHERE id = ?")) {
                ps.setInt(1, id);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? new ParentRow(rs.getInt(1), rs.getString(2)) : null;
                }
            }
        });
    }

    /** Keep statement creation and binding inside the same timed boundary as the ORMs. */
    @Override public List<ParentRow> byIds(List<Integer> ids) {
        if (ids.isEmpty()) return List.of();
        String markers = String.join(",", Collections.nCopies(ids.size(), "?"));
        return withConnection(c -> {
            try (var ps = c.prepareStatement(PARENTS + " WHERE id IN (" + markers + ") ORDER BY id")) {
                for (int i = 0; i < ids.size(); i++) ps.setInt(i + 1, ids.get(i));
                return parentResults(ps);
            }
        });
    }

    @Override public List<ParentRow> filtered(int first, int end, int offset, int size) {
        return withConnection(c -> {
            try (var ps = c.prepareStatement(PARENTS + RANGE + " ORDER BY id DESC LIMIT ? OFFSET ?")) {
                ps.setInt(1, first);
                ps.setInt(2, end);
                ps.setInt(3, size);
                ps.setInt(4, offset);
                return parentResults(ps);
            }
        });
    }

    private static List<ParentRow> parentResults(PreparedStatement ps) throws SQLException {
        try (var rs = ps.executeQuery()) {
            var rows = new ArrayList<ParentRow>();
            while (rs.next()) rows.add(new ParentRow(rs.getInt(1), rs.getString(2)));
            return rows;
        }
    }

    private static final String CHILD_RANGE = " FROM bench_child WHERE parent_id >= ? AND parent_id < ?";

    @Override public long countChildren(int first, int end) {
        return withConnection(c -> {
            try (var ps = c.prepareStatement("SELECT COUNT(id)" + CHILD_RANGE)) {
                ps.setInt(1, first);
                ps.setInt(2, end);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) throw new SQLException("COUNT returned no row");
                    return rs.getLong(1);
                }
            }
        });
    }

    /** Read every group in deterministic database order, including its 64-bit count. */
    @Override public List<ChildCount> grouped(int first, int end) {
        String sql = "SELECT parent_id, COUNT(id)" + CHILD_RANGE + " GROUP BY parent_id ORDER BY parent_id";
        return withConnection(c -> {
            try (var ps = c.prepareStatement(sql)) {
                ps.setInt(1, first);
                ps.setInt(2, end);
                try (var rs = ps.executeQuery()) {
                    var rows = new ArrayList<ChildCount>();
                    while (rs.next()) rows.add(new ChildCount(rs.getInt(1), rs.getLong(2)));
                    return rows;
                }
            }
        });
    }

    @Override public List<ParentRow> page(int offset, int size) {
        return withConnection(c -> parents(c, PARENTS + " ORDER BY id ASC LIMIT ? OFFSET ?", size, offset));
    }

    @Override public List<ParentRow> seek(int after, int size) {
        return withConnection(c -> parents(c, PARENTS + " WHERE id > ? ORDER BY id ASC LIMIT ?", after, size));
    }

    /**
     * Materialize both sides of one ordered inner join. Contiguous rows share one parent
     * object and a fresh child list for that parent. No assumptions about fan-out or ID gaps.
     */
    @Override public List<ParentGraph> join(int first, int end) {
        String sql = "SELECT p.id, p.name, c.id, c.parent_id, c.name FROM bench_parent p " +
                "INNER JOIN bench_child c ON c.parent_id = p.id " +
                "WHERE p.id >= ? AND p.id < ? ORDER BY p.id ASC, c.id ASC";
        return withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setInt(1, first);
                ps.setInt(2, end);
                try (ResultSet rs = ps.executeQuery()) {
                    List<ParentGraph> result = new ArrayList<>();
                    ParentGraph current = null;
                    while (rs.next()) {
                        int id = rs.getInt(1);
                        if (current == null || current.getParent().getId() != id) {
                            current = new ParentGraph(new ParentRow(id, rs.getString(2)), new ArrayList<>());
                            result.add(current);
                        }
                        current.getChildren().add(new ChildRow(rs.getInt(3), rs.getInt(4), rs.getString(5)));
                    }
                    return result;
                }
            }
        });
    }

    /**
     * Load parents in ID order, then fetch children for their actual keys in one IN query.
     * Keep parents with no matches. Empty parent results require no second round trip.
     */
    @Override public List<ParentGraph> load(int first, int end) {
        return withConnection(connection -> {
            List<ParentRow> rows = parents(connection, PARENTS + RANGE + " ORDER BY id ASC", first, end);
            if (rows.isEmpty()) return List.of();
            var byId = new LinkedHashMap<Integer, ParentGraph>();
            for (ParentRow row : rows) byId.put(row.getId(), new ParentGraph(row, new ArrayList<>()));
            // Only the placeholder count changes. Every key remains a typed parameter.
            String placeholders = String.join(",", Collections.nCopies(rows.size(), "?"));
            String sql = "SELECT id, parent_id, name FROM bench_child WHERE parent_id IN (" +
                    placeholders + ") ORDER BY parent_id ASC, id ASC";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int index = 1;
                for (ParentRow row : rows) ps.setInt(index++, row.getId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int parentId = rs.getInt(2);
                        byId.get(parentId).getChildren().add(new ChildRow(rs.getInt(1), parentId, rs.getString(3)));
                    }
                }
            }
            return new ArrayList<>(byId.values());
        });
    }

    @Override public void prepare(List<ParentRow> rows) { inserts = List.copyOf(rows); }

    /**
     * Submit one JDBC batch of assigned-ID inserts per transaction. Some drivers report
     * SUCCESS_NO_INFO, in which case the harness still verifies every persisted value.
     */
    @Override public void batch() {
        write(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("INSERT INTO bench_parent (id, name) VALUES (?, ?)")) {
                for (ParentRow row : inserts) {
                    ps.setInt(1, row.getId());
                    ps.setString(2, row.getName());
                    ps.addBatch();
                }
                int[] counts = ps.executeBatch();
                if (counts.length != inserts.size()) throw new SQLException("Incomplete batch result");
                for (int count : counts) {
                    if (count != 1 && count != Statement.SUCCESS_NO_INFO) throw new SQLException("Unexpected insert count");
                }
                return counts.length;
            }
        });
    }

    /** Use one set-based UPDATE, retaining the driver-reported row count for verification. */
    @Override public int update(int first, int end, String value) {
        return write(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("UPDATE bench_parent SET name = ?" + RANGE)) {
                ps.setString(1, value);
                ps.setInt(2, first);
                ps.setInt(3, end);
                return ps.executeUpdate();
            }
        });
    }

    /** Delete exactly the half-open parent interval in a single statement. */
    @Override public int delete(int first, int end) {
        return write(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("DELETE FROM bench_parent" + RANGE)) {
                ps.setInt(1, first);
                ps.setInt(2, end);
                return ps.executeUpdate();
            }
        });
    }
}
