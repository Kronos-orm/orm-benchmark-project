package com.kotlinorm.ext

import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import org.ktorm.database.Database
import org.ktorm.database.SqlDialect
import org.ktorm.dsl.*
import org.ktorm.expression.AggregateExpression
import org.ktorm.expression.AggregateType
import org.ktorm.expression.ArgumentExpression
import org.ktorm.expression.QueryExpression
import org.ktorm.expression.SqlFormatter
import org.ktorm.logging.NoOpLogger
import org.ktorm.schema.BaseTable
import org.ktorm.schema.IntSqlType
import org.ktorm.schema.LongSqlType
import org.ktorm.schema.int
import org.ktorm.schema.varchar
import javax.sql.DataSource

/**
 * Ktorm's default formatter rejects pagination. Bind both values using the standard
 * argument visitor so pagination uses the same prepared statement path as predicates.
 * Keep this dialect local to the extended executor: a service-loaded dialect would
 * also change the SQL formatter and expression visitor of the original benchmark.
 */
private object PagingDialect : SqlDialect {
    override fun createSqlFormatter(database: Database, beautifySql: Boolean, indentSize: Int): SqlFormatter =
        object : SqlFormatter(database, beautifySql, indentSize) {
            override fun writePagination(expr: QueryExpression) {
                writeKeyword(" limit ")
                visitArgument(ArgumentExpression(requireNotNull(expr.limit), IntSqlType))
                expr.offset?.let {
                    writeKeyword(" offset ")
                    visitArgument(ArgumentExpression(it, IntSqlType))
                }
            }
        }
}

private object Parents : BaseTable<ParentRow>("bench_parent") {
    val id = int("id").primaryKey()
    val name = varchar("name")

    override fun doCreateEntity(row: QueryRowSet, withReferences: Boolean) = ParentRow(row[id]!!, row[name]!!)
}

private object Children : BaseTable<ChildRow>("bench_child") {
    val id = int("id").primaryKey()
    val parentId = int("parent_id")
    val name = varchar("name")

    override fun doCreateEntity(row: QueryRowSet, withReferences: Boolean) =
        ChildRow(row[id]!!, row[parentId]!!, row[name]!!)
}

/** Each worker owns its Ktorm facade. The harness retains ownership of the shared connection pool. */
class KtormExtended : ExtendedExecutor {
    private lateinit var database: Database
    private var pending = emptyList<ParentRow>()

    override fun init(source: DataSource) {
        database = Database.connect(source, dialect = PagingDialect, logger = NoOpLogger)
    }

    private fun range(first: Int, end: Int) = (Parents.id greaterEq first) and (Parents.id less end)

    override fun page(offset: Int, size: Int): List<ParentRow> = database.from(Parents)
        .select(Parents.columns).orderBy(Parents.id.asc()).limit(offset, size)
        .map { Parents.createEntity(it) }

    override fun seek(after: Int, size: Int): List<ParentRow> = database.from(Parents)
        .select(Parents.columns).where { Parents.id greater after }
        .orderBy(Parents.id.asc()).limit(size).map { Parents.createEntity(it) }

    /**
     * Materialize both sides in a single ordered statement. Ktorm's column labels
     * disambiguate the two id and name columns. The ordered map preserves parent
     * order while each child list retains the encounter order from the database.
     */
    override fun join(first: Int, end: Int): List<ParentGraph> {
        val groups = linkedMapOf<ParentRow, MutableList<ChildRow>>()
        database.from(Parents)
            .innerJoin(Children, on = Parents.id eq Children.parentId)
            .select(Parents.columns + Children.columns)
            .where { range(first, end) }
            .orderBy(Parents.id.asc(), Children.id.asc())
            .forEach { row ->
                // Read both sides while the cursor still points at this row.
                groups.getOrPut(Parents.createEntity(row)) { mutableListOf() }.add(Children.createEntity(row))
            }
        return groups.map { (parent, children) -> ParentGraph(parent, children) }
    }

    /**
     * Explicit select-in loading via two Ktorm queries. Empty pages have no child
     * query. Reattach by parent key so a parent without children retains an empty list.
     */
    override fun load(first: Int, end: Int): List<ParentGraph> {
        val parents = database.from(Parents).select(Parents.columns)
            .where { range(first, end) }.orderBy(Parents.id.asc()).map { Parents.createEntity(it) }
        if (parents.isEmpty()) return emptyList()

        // One set query for the whole page, with no lazy database calls during traversal.
        val ids = parents.map { it.id }
        val children = database.from(Children).select(Children.columns)
            .where { Children.parentId inList ids }.orderBy(Children.parentId.asc(), Children.id.asc())
            .map { Children.createEntity(it) }.groupBy { it.parentId }
        return parents.map { ParentGraph(it, children[it.id].orEmpty()) }
    }

    /** Read both columns on a hit and return null for an empty result. */
    override fun byId(id: Int): ParentRow? = database.from(Parents)
        .select(Parents.columns).where { Parents.id eq id }
        .map { Parents.createEntity(it) }.singleOrNull()

    /** Database membership and ordering determine the rows, independent of input order. */
    override fun byIds(ids: List<Int>): List<ParentRow> = database.from(Parents)
        .select(Parents.columns).where { Parents.id inList ids }
        .orderBy(Parents.id.asc()).map { Parents.createEntity(it) }

    /** Both the first row and a later page use the same parameterized SQL pagination. */
    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> = database.from(Parents)
        .select(Parents.columns).where { range(first, end) }
        .orderBy(Parents.id.desc()).limit(offset, size).map { Parents.createEntity(it) }

    private fun childRange(first: Int, end: Int) =
        (Children.parentId greaterEq first) and (Children.parentId less end)

    /** Ktorm count() uses IntSqlType. Read the native COUNT(*) as a Long without narrowing or SQL casts. */
    private fun childCount() =
        AggregateExpression(AggregateType.COUNT, argument = null, sqlType = LongSqlType).aliased("child_count")

    override fun countChildren(first: Int, end: Int): Long {
        val total = childCount()
        return database.from(Children).select(total).where { childRange(first, end) }
            .map { it[total]!! }.single()
    }

    /** Use one grouped query and read its labelled count alongside the parent key. */
    override fun grouped(first: Int, end: Int): List<ChildCount> {
        val total = childCount()
        return database.from(Children).select(Children.parentId, total)
            .where { childRange(first, end) }.groupBy(Children.parentId).orderBy(Children.parentId.asc())
            .map { ChildCount(it[Children.parentId]!!, it[total]!!) }
    }

    override fun prepare(rows: List<ParentRow>) {
        pending = rows.toList()
    }

    /** Ktorm executes the homogeneous parameter sets as one JDBC batch inside the transaction. */
    override fun batch() {
        database.useTransaction {
            val counts = database.batchInsert(Parents) {
                for (row in pending) item { table ->
                    set(table.id, row.id)
                    set(table.name, row.name)
                }
            }
            // SUCCESS_NO_INFO is valid. The harness independently verifies the stored values.
            check(counts.size == pending.size && counts.all { it == 1 || it == java.sql.Statement.SUCCESS_NO_INFO })
        }
    }

    override fun update(first: Int, end: Int, value: String): Int = database.useTransaction {
        database.update(Parents) { table ->
            set(table.name, value)
            where { range(first, end) }
        }
    }

    override fun delete(first: Int, end: Int): Int = database.useTransaction {
        database.delete(Parents) { range(first, end) }
    }

    override fun close() {
        pending = emptyList()
    }
}
