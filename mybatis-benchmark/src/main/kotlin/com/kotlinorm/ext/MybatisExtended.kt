package com.kotlinorm.ext

import com.baomidou.mybatisplus.core.MybatisConfiguration
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder
import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import org.apache.ibatis.annotations.Delete
import org.apache.ibatis.annotations.Insert
import org.apache.ibatis.annotations.Param
import org.apache.ibatis.annotations.Select
import org.apache.ibatis.annotations.Update
import org.apache.ibatis.logging.nologging.NoLoggingImpl
import org.apache.ibatis.mapping.Environment
import org.apache.ibatis.session.ExecutorType
import org.apache.ibatis.session.LocalCacheScope
import org.apache.ibatis.session.SqlSession
import org.apache.ibatis.session.SqlSessionFactory
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory
import java.sql.Statement
import javax.sql.DataSource

/** Constructor columns are ordered exactly like the SELECT list, including the two distinct names. */
data class JoinedParentChild(val id: Int, val name: String, val childId: Int, val childName: String)

/** Use bound parameters throughout. Physical LIMIT keeps offset handling on the server. */
interface ParentChildMapper {
    @Select("SELECT id, name FROM bench_parent ORDER BY id ASC LIMIT #{size} OFFSET #{offset}")
    fun page(@Param("offset") offset: Int, @Param("size") size: Int): List<ParentRow>

    @Select("SELECT id, name FROM bench_parent WHERE id > #{after} ORDER BY id ASC LIMIT #{size}")
    fun seek(@Param("after") after: Int, @Param("size") size: Int): List<ParentRow>

    @Select("SELECT id, name FROM bench_parent WHERE id = #{id}")
    fun byId(@Param("id") id: Int): ParentRow?

    /** Keep missing IDs in the bound list. An empty input still executes one valid query. */
    @Select("""<script>
        SELECT id, name FROM bench_parent WHERE
        <choose>
            <when test="ids.size > 0">
                id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </when>
            <otherwise>1 = 0</otherwise>
        </choose>
        ORDER BY id ASC
        </script>""")
    fun byIds(@Param("ids") ids: List<Int>): List<ParentRow>

    @Select("""
        SELECT id, name FROM bench_parent WHERE id >= #{first} AND id < #{end}
        ORDER BY id DESC LIMIT #{size} OFFSET #{offset}
    """)
    fun filtered(
        @Param("first") first: Int, @Param("end") end: Int,
        @Param("offset") offset: Int, @Param("size") size: Int
    ): List<ParentRow>

    @Select("SELECT COUNT(*) FROM bench_child WHERE parent_id >= #{first} AND parent_id < #{end}")
    fun countChildren(@Param("first") first: Int, @Param("end") end: Int): Long

    @Select("""
        SELECT parent_id AS parentId, COUNT(*) AS count FROM bench_child
        WHERE parent_id >= #{first} AND parent_id < #{end}
        GROUP BY parent_id ORDER BY parent_id ASC
    """)
    fun grouped(@Param("first") first: Int, @Param("end") end: Int): List<ChildCount>

    @Select("""
        SELECT p.id, p.name, c.id AS childId, c.name AS childName
        FROM bench_parent p INNER JOIN bench_child c ON c.parent_id = p.id
        WHERE p.id >= #{first} AND p.id < #{end}
        ORDER BY p.id ASC, c.id ASC
    """)
    fun joined(@Param("first") first: Int, @Param("end") end: Int): List<JoinedParentChild>

    @Select("SELECT id, name FROM bench_parent WHERE id >= #{first} AND id < #{end} ORDER BY id ASC")
    fun parents(@Param("first") first: Int, @Param("end") end: Int): List<ParentRow>

    @Select("""<script>
        SELECT id, parent_id AS parentId, name FROM bench_child
        WHERE parent_id IN
        <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        ORDER BY parent_id ASC, id ASC
        </script>""")
    fun children(@Param("ids") ids: List<Int>): List<ChildRow>

    @Insert("INSERT INTO bench_parent (id, name) VALUES (#{id}, #{name})")
    fun insert(row: ParentRow): Int

    @Update("UPDATE bench_parent SET name = #{value} WHERE id >= #{first} AND id < #{end}")
    fun update(@Param("first") first: Int, @Param("end") end: Int, @Param("value") value: String): Int

    @Delete("DELETE FROM bench_parent WHERE id >= #{first} AND id < #{end}")
    fun delete(@Param("first") first: Int, @Param("end") end: Int): Int
}

/** One factory per worker. Each operation owns a fresh session while the harness owns the pool. */
class MybatisExtended : ExtendedExecutor {
    private lateinit var factory: SqlSessionFactory
    private var inserts: List<ParentRow> = emptyList()

    /**
     * Mirror the basic MyBatis benchmark configuration. Assigned IDs require no generated keys.
     * Disable result caches so each measured request reaches the database, even on hot keys.
     */
    override fun init(source: DataSource) {
        val configuration = MybatisConfiguration().apply {
            environment = Environment("extended", JdbcTransactionFactory(), source)
            isMapUnderscoreToCamelCase = true
            isUseGeneratedKeys = false
            defaultExecutorType = ExecutorType.SIMPLE
            localCacheScope = LocalCacheScope.STATEMENT
            isCacheEnabled = false
            logImpl = NoLoggingImpl::class.java
            addMapper(ParentChildMapper::class.java)
        }
        factory = MybatisSqlSessionFactoryBuilder().build(configuration)
    }

    /** Materialize every returned row before closing the read session. */
    private inline fun <T> read(block: (ParentChildMapper) -> T): T =
        factory.openSession(true).use { block(it.getMapper(ParentChildMapper::class.java)) }

    override fun page(offset: Int, size: Int) = read { it.page(offset, size) }

    override fun seek(after: Int, size: Int) = read { it.seek(after, size) }

    override fun byId(id: Int) = read { it.byId(id) }

    override fun byIds(ids: List<Int>) = read { it.byIds(ids) }

    override fun filtered(first: Int, end: Int, offset: Int, size: Int) =
        read { it.filtered(first, end, offset, size) }

    override fun countChildren(first: Int, end: Int) = read { it.countChildren(first, end) }

    override fun grouped(first: Int, end: Int) = read { it.grouped(first, end) }

    /** The ordered join places each parent's children together, so fold them in a single pass. */
    override fun join(first: Int, end: Int): List<ParentGraph> = read { mapper ->
        val graphs = ArrayList<ParentGraph>()
        var children = ArrayList<ChildRow>()
        for (row in mapper.joined(first, end)) {
            // Append each parent once and retain all children in the order returned by the database.
            if (graphs.lastOrNull()?.parent?.id != row.id) {
                children = ArrayList()
                graphs.add(ParentGraph(ParentRow(row.id, row.name), children))
            }
            children.add(ChildRow(row.childId, row.id, row.childName))
        }
        graphs
    }

    /** Two set queries prevent per-parent lazy reads. Empty ranges must not produce an empty IN clause. */
    override fun load(first: Int, end: Int): List<ParentGraph> = read { mapper ->
        val parents = mapper.parents(first, end)
        if (parents.isEmpty()) return@read emptyList()
        val children = mapper.children(parents.map { it.id }).groupBy { it.parentId }
        parents.map { ParentGraph(it, children[it.id].orEmpty()) }
    }

    /** Snapshot the input list outside the measured transaction. ParentRow itself is immutable. */
    override fun prepare(rows: List<ParentRow>) {
        inserts = rows.toList()
    }

    /**
     * SIMPLE returns an exact affected count for bulk DML. BATCH queues inserts until flush.
     * Both paths commit once and roll back a failed operation before the session is closed.
     */
    private inline fun <T> transaction(
        type: ExecutorType,
        block: (SqlSession, ParentChildMapper) -> T
    ): T = factory.openSession(type, false).use { session ->
        try {
            val result = block(session, session.getMapper(ParentChildMapper::class.java))
            session.commit()
            result
        } catch (failure: Throwable) {
            session.rollback()
            throw failure
        }
    }

    /**
     * A stable INSERT shape allows MyBatis to accumulate one prepared-statement batch.
     * Queued mapper return values are placeholders. Check the actual flush counts before commit.
     */
    override fun batch() {
        transaction(ExecutorType.BATCH) { session, mapper ->
            for (row in inserts) mapper.insert(row)
            val results = session.flushStatements()
            if (inserts.isNotEmpty()) {
                val counts = results.single().updateCounts
                check(counts.size == inserts.size)
                // Some drivers report success without an exact count. The harness also verifies stored rows.
                check(counts.all { it == 1 || it == Statement.SUCCESS_NO_INFO })
            }
        }
    }

    override fun update(first: Int, end: Int, value: String): Int =
        transaction(ExecutorType.SIMPLE) { _, mapper -> mapper.update(first, end, value) }

    override fun delete(first: Int, end: Int): Int =
        transaction(ExecutorType.SIMPLE) { _, mapper -> mapper.delete(first, end) }

    override fun close() {
        inserts = emptyList()
    }
}
