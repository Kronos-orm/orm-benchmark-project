package com.kotlinorm.kronosBenchmark

import com.kotlinorm.BenchmarkExecutor
import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.FixtureRow
import com.kotlinorm.GroupedProjectionPreflight
import com.kotlinorm.Kronos
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.max
import com.kotlinorm.kronosBenchmark.pojo.BenchChild
import com.kotlinorm.kronosBenchmark.pojo.BenchParent
import com.kotlinorm.kronosBenchmark.pojo.User
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.wrappers.KronosJdbcWrapper
import javax.sql.DataSource

/** Each executor owns its prepared inputs and wrapper. The harness owns the connection pool. */
class KronosExecutor private constructor(
    private val installGlobalDataSource: Boolean
) : BenchmarkExecutor, ExtendedExecutor, GroupedProjectionPreflight {
    constructor() : this(installGlobalDataSource = true)

    companion object {
        /** Concurrent workers pass their wrapper explicitly and never replace the global data source. */
        @JvmStatic
        fun forWorker() = KronosExecutor(installGlobalDataSource = false)
    }

    private lateinit var wrapper: KronosJdbcWrapper
    private var users: List<User> = emptyList()
    private var pending = emptyList<BenchParent>()

    override fun init(dataSource: DataSource) {
        Kronos.logging.enabled = false
        Kronos.naming.column = Naming.LINE_HUMP
        Kronos.naming.table = Naming.LINE_HUMP
        Kronos.timeZone = "UTC"
        // All candidates use normal checked type conversion; no per-ORM strict-mode shortcut.
        Kronos.codec.mode = CodecMode.AUTO
        wrapper = KronosJdbcWrapper(dataSource)
        if (installGlobalDataSource) Kronos.dataSource = wrapper
    }

    override fun queryEntities(firstId: Int, rowCount: Int): List<Any> {
        val end = firstId + rowCount
        return User().select().where { it.id >= firstId && it.id < end }
            .orderBy { it.id }.cascade(false).toList(wrapper)
    }

    override fun queryMaps(firstId: Int, rowCount: Int): List<Map<String, Any?>> {
        val end = firstId + rowCount
        return User().select().where { it.id >= firstId && it.id < end }
            .orderBy { it.id }.cascade(false).toMapList(wrapper)
    }

    override fun queryNames(firstId: Int, rowCount: Int): List<String> {
        val end = firstId + rowCount
        return User().select { it.name }.where { it.id >= firstId && it.id < end }
            .orderBy { it.id }.cascade(false).toList<String>(wrapper)
    }

    override fun prepareInsert(rows: List<FixtureRow>) {
        users = rows.map { row -> User(
                id = row.id,
                uid = row.uid,
                name = row.name,
                age = row.age,
                sex = row.sex,
                height = row.height,
                weight = row.weight,
                score = row.score,
                salary = row.salary,
                birthday = row.birthday,
                email = row.email,
                address = row.address,
                comment = row.comment,
                version = row.version,
                deleted = row.deleted,
                createTime = row.createTime,
                updateTime = row.updateTime,
        ) }
    }

    override fun insertTransaction(): Int = Kronos.transact(wrapper) {
        users.sumOf { it.insert().cascade(false).execute(wrapper).affectedRows }
    }

    override fun page(offset: Int, size: Int): List<ParentRow> =
        BenchParent().select { ParentRow(it.id, it.name) }.orderBy { it.id }.skip(offset).take(size)
            .toList(wrapper)

    override fun seek(after: Int, size: Int): List<ParentRow> =
        BenchParent().select { ParentRow(it.id, it.name) }.where { it.id > after }.orderBy { it.id }.take(size)
            .toList(wrapper)

    /**
     * Read all five columns through Kronos constructor mapping in one ordered query.
     * The mapper binds duplicate names by position and the measured operation
     * includes both DTO materialization and grouping into parent graphs.
     */
    override fun join(first: Int, end: Int): List<ParentGraph> {
        val rows: List<JoinedRow> = BenchParent().join(BenchChild()) { parent, child ->
            innerJoin { parent.id == child.parentId }
                .select { JoinedRow(parent.id, parent.name, child.id, child.parentId, child.name) }
                .where { parent.id >= first && parent.id < end }
                .orderBy { [parent.id, child.id] }
        }.toList(wrapper)
        return rows.orderedGraphs()
    }

    /**
     * The native single-FK cascade batches multiple parents into one child IN query.
     * The association has no database ordering contract, so order each group explicitly
     * before returning the same shape as the joined variant.
     */
    override fun load(first: Int, end: Int): List<ParentGraph> {
        val parents = BenchParent().select().where { it.id >= first && it.id < end }
            .orderBy { it.id }.cascade { [BenchParent::children] }.toList(wrapper)
        return parents.map { parent ->
            // Copy each child exactly once. Only sort the DTOs if this group is out of order.
            val source = parent.children.orEmpty()
            val children = ArrayList<ChildRow>(source.size)
            var ordered = true
            var previous = Int.MIN_VALUE
            for (child in source) {
                if (child.id < previous) ordered = false
                children.add(ChildRow(child.id, child.parentId, child.name))
                previous = child.id
            }
            if (!ordered) children.sortBy { it.id }
            ParentGraph(ParentRow(parent.id, parent.name), children)
        }
    }

    override fun byId(id: Int): ParentRow? =
        BenchParent().select { ParentRow(it.id, it.name) }.where { it.id == id }
            .firstOrNull(wrapper)

    override fun byIds(ids: List<Int>): List<ParentRow> =
        BenchParent().select { ParentRow(it.id, it.name) }.where { it.id in ids }.orderBy { it.id }
            .toList(wrapper)

    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> =
        BenchParent().select { ParentRow(it.id, it.name) }.where { it.id >= first && it.id < end }
            .orderByDesc { it.id }.skip(offset).take(size)
            .toList(wrapper)

    /** COUNT(*) returns a single BIGINT even when no child matches. */
    override fun countChildren(first: Int, end: Int): Long =
        BenchChild().select { count().alias("childCount") }
            .where { it.parentId >= first && it.parentId < end }.cascade(false)
            .first<Long>(wrapper)

    /**
     * Construct each grouped result directly from the two projected columns.
     * This preserves the shared ChildCount result contract while avoiding the
     * intermediate KPojo projection and a second client-side DTO conversion.
     */
    override fun grouped(first: Int, end: Int): List<ChildCount> =
        BenchChild().select { ChildCount(it.parentId, count() as Long) }
            .where { it.parentId >= first && it.parentId < end }
            .groupBy { it.parentId }.orderBy { it.parentId }
            .toList(wrapper)

    /**
     * Compare direct constructor projection with the former KPojo-plus-DTO mapping
     * outside the measured interval. This guards SQL result order, count width and
     * the common ChildCount values without adding work to grouped() itself.
     */
    override fun verifyGroupedProjection(first: Int, end: Int) {
        val mapped = groupedViaKPojo(first, end)
        val constructed = grouped(first, end)
        check(mapped == constructed) {
            "Constructor grouped projection differs from the KPojo mapping path"
        }
    }

    /** An ungrouped aggregate on an empty input must still produce one row. */
    override fun verifyNullableAggregate() {
        val values = BenchChild().select { max(it.parentId).alias("lastParent") }
            .where { it.parentId > 10000 }.cascade(false).toList<Int?>(wrapper)
        check(values.size == 1 && values.single() == null) { "Empty MAX must return one SQL NULL" }
    }

    /** Exercise the same range update as the timed path, then force a rollback outside JMH. */
    override fun verifyRangeRollback() {
        val failure = IllegalStateException("Intentional preflight rollback")
        val thrown = runCatching {
            Kronos.transact<Unit>(wrapper) {
                // Verify that both affected rows are visible within this transaction.
                check(update(42, 44, "rollback") == 2)
                check(byId(43) == ParentRow(43, "rollback"))
                throw failure
            }
        }.exceptionOrNull()
        check(thrown === failure) { "Range update did not propagate the expected failure" }
        // The following calls borrow a connection after the transaction has ended.
        check(byId(42) == ParentRow(42, "p42") && byId(43) == ParentRow(43, "p43"))
    }

    /** Retain the previous mapping path solely as an untimed correctness oracle. */
    private fun groupedViaKPojo(first: Int, end: Int): List<ChildCount> =
        BenchChild().select { [it.parentId, count().alias("childCount")] }
            .where { it.parentId >= first && it.parentId < end }
            .groupBy { it.parentId }.orderBy { it.parentId }.cascade(false)
            .toList(wrapper).map { ChildCount(it.parentId, checkNotNull(it.childCount)) }

    override fun prepare(rows: List<ParentRow>) {
        pending = rows.map { BenchParent(it.id, it.name) }
    }

    /** Adjacent homogeneous inserts become one JDBC batch in the action task's own transaction. */
    override fun batch() {
        val tasks = pending.map { it.insert().cascade(false).build(wrapper) }
        check(tasks.merge().execute(wrapper).affectedRows == pending.size)
    }

    override fun update(first: Int, end: Int, value: String): Int =
        BenchParent().where { it.id >= first && it.id < end }.update { it.name = value }
            .cascade(false).execute(wrapper).affectedRows

    override fun delete(first: Int, end: Int): Int =
        BenchParent().where { it.id >= first && it.id < end }.delete()
            .cascade(false).execute(wrapper).affectedRows

    override fun close() {
        users = emptyList()
        pending = emptyList()
    }
}
