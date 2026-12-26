package com.kotlinorm.ext

import com.baomidou.mybatisplus.core.MybatisConfiguration
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder
import com.baomidou.mybatisplus.extension.kotlin.KtQueryWrapper
import com.baomidou.mybatisplus.extension.kotlin.KtUpdateWrapper
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import com.kotlinorm.mybatisBenchmark.ChildMapper
import com.kotlinorm.mybatisBenchmark.ChildRecord
import com.kotlinorm.mybatisBenchmark.ParentMapper
import com.kotlinorm.mybatisBenchmark.ParentRecord
import com.kotlinorm.mybatisBenchmark.childGroups
import com.kotlinorm.mybatisBenchmark.filteredParents
import com.kotlinorm.mybatisBenchmark.parentJoin
import com.kotlinorm.mybatisBenchmark.parentPage
import com.kotlinorm.mybatisBenchmark.parentSeek
import org.apache.ibatis.logging.nologging.NoLoggingImpl
import org.apache.ibatis.mapping.Environment
import org.apache.ibatis.session.ExecutorType
import org.apache.ibatis.session.LocalCacheScope
import org.apache.ibatis.session.SqlSession
import org.apache.ibatis.session.SqlSessionFactory
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory
import java.sql.Statement
import javax.sql.DataSource

/** One factory per worker. Each operation owns a fresh session while the harness owns the pool. */
class MybatisExtended : ExtendedExecutor {
    private lateinit var factory: SqlSessionFactory
    private var inserts: List<ParentRecord> = emptyList()

    /**
     * Mirror the basic MyBatis benchmark configuration. Assigned IDs require no generated keys.
     * Disable result caches so each measured request reaches the database, even on hot keys.
     */
    override fun init(dataSource: DataSource) {
        val configuration = MybatisConfiguration().apply {
            environment = Environment("extended", JdbcTransactionFactory(), dataSource)
            isMapUnderscoreToCamelCase = true
            isUseGeneratedKeys = false
            defaultExecutorType = ExecutorType.SIMPLE
            localCacheScope = LocalCacheScope.STATEMENT
            isCacheEnabled = false
            logImpl = NoLoggingImpl::class.java
            addMapper(ParentMapper::class.java)
            addMapper(ChildMapper::class.java)
        }
        factory = MybatisSqlSessionFactoryBuilder().build(configuration)
    }

    private inline fun <T> read(block: (ParentMapper) -> T): T =
        factory.openSession(true).use { block(it.getMapper(ParentMapper::class.java)) }

    override fun page(offset: Int, size: Int) = read { it.rows(parentPage(offset, size)) }

    override fun seek(after: Int, size: Int) = read { it.rows(parentSeek(after, size)) }

    override fun byId(id: Int) = read { it.selectById(id)?.row() }

    override fun byIds(ids: List<Int>) = read { mapper ->
        val query = KtQueryWrapper(ParentRecord::class.java)
        // A primary key cannot be null. Preserve the empty query's round trip without emitting IN ().
        if (ids.isEmpty()) query.isNull(ParentRecord::id) else query.`in`(ParentRecord::id, ids)
        mapper.selectList(query.orderByAsc(ParentRecord::id)).map(ParentRecord::row)
    }

    override fun filtered(first: Int, end: Int, offset: Int, size: Int) =
        read { it.rows(filteredParents(first, end, offset, size)) }

    override fun countChildren(first: Int, end: Int): Long = factory.openSession(true).use { session ->
        val query = KtQueryWrapper(ChildRecord::class.java)
            .ge(ChildRecord::parentId, first).lt(ChildRecord::parentId, end)
        session.getMapper(ChildMapper::class.java).selectCount(query)
    }

    override fun grouped(first: Int, end: Int) = factory.openSession(true).use { session ->
        session.getMapper(ChildMapper::class.java).groups(childGroups(first, end))
    }

    /** The ordered join places each parent's children together, so fold them in a single pass. */
    override fun join(first: Int, end: Int): List<ParentGraph> = read { mapper ->
        val graphs = ArrayList<ParentGraph>()
        var children = ArrayList<ChildRow>()
        for (row in mapper.joined(parentJoin(first, end))) {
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
    override fun load(first: Int, end: Int): List<ParentGraph> = factory.openSession(true).use { session ->
        val parentQuery = KtQueryWrapper(ParentRecord::class.java)
            .ge(ParentRecord::id, first).lt(ParentRecord::id, end).orderByAsc(ParentRecord::id)
        val parents = session.getMapper(ParentMapper::class.java).selectList(parentQuery)
        if (parents.isEmpty()) return@use emptyList()
        val childQuery = KtQueryWrapper(ChildRecord::class.java)
            .`in`(ChildRecord::parentId, parents.map { it.id })
            .orderByAsc(ChildRecord::parentId).orderByAsc(ChildRecord::id)
        val children = session.getMapper(ChildMapper::class.java).selectList(childQuery)
            .groupBy(ChildRecord::parentId, ChildRecord::row)
        parents.map { ParentGraph(it.row(), children[it.id].orEmpty()) }
    }

    /** Prepare native inputs before timing the transaction, just like the other adapters. */
    override fun prepare(rows: List<ParentRow>) {
        inserts = rows.map { ParentRecord(it.id, it.name) }
    }

    /**
     * SIMPLE returns an exact affected count for bulk DML. BATCH queues inserts until flush.
     * Both paths commit once and roll back a failed operation before the session is closed.
     */
    private inline fun <T> transaction(
        type: ExecutorType,
        block: (SqlSession, ParentMapper) -> T
    ): T = factory.openSession(type, false).use { session ->
        try {
            val result = block(session, session.getMapper(ParentMapper::class.java))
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
        transaction(ExecutorType.SIMPLE) { _, mapper ->
            val update = KtUpdateWrapper(ParentRecord::class.java)
                .set(ParentRecord::name, value)
                .ge(ParentRecord::id, first).lt(ParentRecord::id, end)
            mapper.update(null, update)
        }

    override fun delete(first: Int, end: Int): Int =
        transaction(ExecutorType.SIMPLE) { _, mapper ->
            val range = KtQueryWrapper(ParentRecord::class.java)
                .ge(ParentRecord::id, first).lt(ParentRecord::id, end)
            mapper.delete(range)
        }

    override fun close() {
        inserts = emptyList()
    }
}
