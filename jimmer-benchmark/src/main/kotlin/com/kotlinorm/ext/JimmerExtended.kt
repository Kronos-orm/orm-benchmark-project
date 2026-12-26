package com.kotlinorm.ext

import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import com.kotlinorm.jimmerBenchmark.benchmarkDialect
import org.babyfish.jimmer.kt.new
import org.babyfish.jimmer.sql.ast.mutation.SaveMode
import org.babyfish.jimmer.sql.kt.KSqlClient
import org.babyfish.jimmer.sql.kt.ast.expression.*
import org.babyfish.jimmer.sql.kt.fetcher.newFetcher
import org.babyfish.jimmer.sql.kt.newKSqlClient
import org.babyfish.jimmer.sql.runtime.ConnectionManager
import java.sql.Connection
import javax.sql.DataSource

/** Each worker owns its client and prepared inputs. The pool belongs to the trial. */
class JimmerExtended : ExtendedExecutor {
    private lateinit var source: DataSource
    private lateinit var client: KSqlClient
    private var inserts = emptyList<JimmerParent>()

    // A fetch plan contains no query results. Children are ordered by the association metadata.
    private val graph = newFetcher(JimmerParent::class).by {
        name()
        children { name() }
    }

    /** Enable Jimmer's explicit batch path and allow one collection fetch for the 100-parent range. */
    override fun init(dataSource: DataSource) {
        this.source = dataSource
        client = newKSqlClient {
            setConnectionManager(ConnectionManager.simpleConnectionManager(dataSource))
            setDialect(benchmarkDialect())
            setCaches { /* Deliberately no result or association cache. */ }
            setDefaultListBatchSize(100)
            setExplicitBatchEnabled(true)
        }
    }

    override fun page(offset: Int, size: Int): List<ParentRow> =
        client.createQuery(JimmerParent::class) {
            orderBy(table.id.asc())
            select(table)
        }.limit(size, offset.toLong()).execute().map { ParentRow(it.id, it.name) }

    override fun seek(after: Int, size: Int): List<ParentRow> =
        client.createQuery(JimmerParent::class) {
            where(table.id gt after)
            orderBy(table.id.asc())
            select(table)
        }.limit(size).execute().map { ParentRow(it.id, it.name) }

    /**
     * Select the parent and child together so the association contributes an inner join.
     * Group the ordered tuples inside the measured operation, keeping all child rows.
     */
    override fun join(first: Int, end: Int): List<ParentGraph> {
        val rows = client.createQuery(JimmerParent::class) {
            val child = table.asTableEx().children
            where(table.id ge first, table.id lt end)
            orderBy(table.id.asc(), child.id.asc())
            select(table, child)
        }.execute()
        // groupBy preserves the first occurrence of each parent and each group's SQL order.
        return rows.groupBy { it._1.id }.values.map { group ->
            val parent = group.first()._1
            ParentGraph(ParentRow(parent.id, parent.name), group.map { (_, child) ->
                ChildRow(child.id, child.parent.id, child.name)
            })
        }
    }

    /** Native collection fetching attaches children to their parent without per-parent queries. */
    override fun load(first: Int, end: Int): List<ParentGraph> =
        client.createQuery(JimmerParent::class) {
            where(table.id ge first, table.id lt end)
            orderBy(table.id.asc())
            select(table.fetch(graph))
        }.execute().map { parent ->
            ParentGraph(ParentRow(parent.id, parent.name), parent.children.map {
                ChildRow(it.id, parent.id, it.name)
            })
        }

    /** Always issue the primary key query, including for an absent parent. */
    override fun byId(id: Int): ParentRow? =
        client.createQuery(JimmerParent::class) {
            where(table.id eq id)
            select(table)
        }.execute().singleOrNull()?.let { ParentRow(it.id, it.name) }

    /** A single membership predicate lets SQL discard missing and duplicate keys. */
    override fun byIds(ids: List<Int>): List<ParentRow> =
        client.createQuery(JimmerParent::class) {
            where(table.id valueIn ids)
            orderBy(table.id.asc())
            select(table)
        }.execute().map { ParentRow(it.id, it.name) }

    /** Apply the range and descending order before the server takes the requested window. */
    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> =
        client.createQuery(JimmerParent::class) {
            where(table.id ge first, table.id lt end)
            orderBy(table.id.desc())
            select(table)
        }.limit(size, offset.toLong()).execute().map { ParentRow(it.id, it.name) }

    /** The generated parentId expression reads the foreign key without joining the parent table. */
    override fun countChildren(first: Int, end: Int): Long =
        client.createQuery(JimmerChild::class) {
            where(table.parentId ge first, table.parentId lt end)
            select(count(table.id))
        }.execute().single()

    /** Aggregate and order by the same foreign key on the server. */
    override fun grouped(first: Int, end: Int): List<ChildCount> =
        client.createQuery(JimmerChild::class) {
            val parentId = table.parentId
            where(parentId ge first, parentId lt end)
            groupBy(parentId)
            orderBy(parentId.asc())
            select(parentId, count(table.id))
        }.execute().map { ChildCount(it._1, it._2) }

    override fun prepare(rows: List<ParentRow>) {
        inserts = rows.map { row ->
            new(JimmerParent::class).by {
                id = row.id
                name = row.name
            }
        }
    }

    /** Assigned primary keys and INSERT_ONLY avoid an existence query or upsert. */
    override fun batch() {
        transaction { connection ->
            client.entities.forConnection(connection).saveEntities(inserts, SaveMode.INSERT_ONLY) {
                // MySQL does not guarantee individual counts for batches. Inputs have
                // explicit IDs, and the harness checks every committed row separately.
                setDumbBatchAcceptable(true)
            }
        }
    }

    override fun update(first: Int, end: Int, value: String): Int = transaction { connection ->
        client.executeUpdate(JimmerParent::class, connection) {
            set(table.name, value)
            where(table.id ge first, table.id lt end)
        }
    }

    /** The write fixture has no dependent rows. Request one physical bulk delete. */
    override fun delete(first: Int, end: Int): Int = transaction { connection ->
        client.executeDelete(JimmerParent::class, connection) {
            disableDissociation()
            where(table.id ge first, table.id lt end)
        }
    }

    /**
     * Share one explicit connection with the Jimmer command, just like the existing insert adapter.
     * Only the transaction lifecycle uses the pool directly. Jimmer issues all statements.
     */
    private inline fun <T> transaction(operation: (Connection) -> T): T = source.connection.use { connection ->
        connection.autoCommit = false
        try {
            val result = operation(connection)
            connection.commit()
            result
        } catch (failure: Throwable) {
            // Keep the original failure visible even if the database also refuses rollback.
            runCatching { connection.rollback() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun close() { inserts = emptyList() }
}
