package com.kotlinorm.ext

import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.Kronos
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.beans.config.CodecMode
import com.kotlinorm.beans.config.Naming
import com.kotlinorm.beans.task.KronosActionTask.Companion.merge
import com.kotlinorm.functions.bundled.exts.PolymerizationFunctions.count
import com.kotlinorm.interfaces.KPojo
import com.kotlinorm.orm.insert.insert
import com.kotlinorm.orm.join.join
import com.kotlinorm.orm.select.select
import com.kotlinorm.orm.select.where
import com.kotlinorm.wrappers.KronosJdbcWrapper
import javax.sql.DataSource

@Table("bench_parent")
internal class BenchParent(
    @PrimaryKey var id: Int = 0,
    var name: String = "",
    @Cascade(["id"], ["parentId"]) var children: List<BenchChild>? = null
) : KPojo

@Table("bench_child")
internal class BenchChild(
    @PrimaryKey var id: Int = 0,
    var parentId: Int = 0,
    var name: String = ""
) : KPojo

/** Each worker owns its wrapper and prepared inputs. Only the harness owns the pool. */
class KronosExtended : ExtendedExecutor {
    private lateinit var wrapper: KronosJdbcWrapper
    private var pending = emptyList<BenchParent>()

    override fun init(source: DataSource) {
        Kronos.logging.enabled = false
        Kronos.naming.column = Naming.LINE_HUMP
        Kronos.naming.table = Naming.LINE_HUMP
        Kronos.timeZone = "UTC"
        Kronos.codec.mode = CodecMode.AUTO
        // Pass the worker's wrapper explicitly, including for cascades, instead of changing the global pool.
        wrapper = KronosJdbcWrapper(source)
    }

    override fun page(offset: Int, size: Int): List<ParentRow> =
        BenchParent().select().orderBy { it.id }.skip(offset).take(size).cascade(false)
            .toList(wrapper).map { ParentRow(it.id, it.name) }

    override fun seek(after: Int, size: Int): List<ParentRow> =
        BenchParent().select().where { it.id > after }.orderBy { it.id }.take(size).cascade(false)
            .toList(wrapper).map { ParentRow(it.id, it.name) }

    /**
     * Fetch all five columns in a single ordered query. Explicit labels distinguish
     * the two identifiers and names and retain the child's actual foreign key.
     * Grouping happens inside the measured operation, preserving encounter order.
     */
    override fun join(first: Int, end: Int): List<ParentGraph> {
        val rows = BenchParent().join(BenchChild()) { parent, child ->
            innerJoin { parent.id == child.parentId }
                .select { [parent.id, parent.name, child.id.alias("childId"), child.parentId, child.name.alias("childName")] }
                .where { parent.id >= first && parent.id < end }
                .orderBy { [parent.id, child.id] }
                .cascade(false)
        }.toMapList(wrapper)
        // Group rows by their physical parent key, without issuing a second fetch.
        return rows.groupBy { it.getValue("id") as Int }.map { (id, group) ->
            val parent = ParentRow(id, group.first().getValue("name") as String)
            ParentGraph(parent, group.map {
                ChildRow(it.getValue("childId") as Int, it.getValue("parentId") as Int, it.getValue("childName") as String)
            })
        }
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
            val children = parent.children.orEmpty().sortedBy { it.id }
                .map { ChildRow(it.id, it.parentId, it.name) }
            ParentGraph(ParentRow(parent.id, parent.name), children)
        }
    }

    override fun byId(id: Int): ParentRow? =
        BenchParent().select().where { it.id == id }.cascade(false)
            .firstOrNull(wrapper)?.let { ParentRow(it.id, it.name) }

    override fun byIds(ids: List<Int>): List<ParentRow> =
        BenchParent().select().where { it.id in ids }.orderBy { it.id }.cascade(false)
            .toList(wrapper).map { ParentRow(it.id, it.name) }

    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> =
        BenchParent().select().where { it.id >= first && it.id < end }
            .orderByDesc { it.id }.skip(offset).take(size).cascade(false)
            .toList(wrapper).map { ParentRow(it.id, it.name) }

    /** COUNT(*) returns a single BIGINT even when no child matches. */
    override fun countChildren(first: Int, end: Int): Long =
        BenchChild().select { count().alias("childCount") }
            .where { it.parentId >= first && it.parentId < end }.cascade(false)
            .first<Long>(wrapper)

    /** Group on the mapped parent_id column and read the aggregate by its projection alias. */
    override fun grouped(first: Int, end: Int): List<ChildCount> =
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
        pending = emptyList()
    }
}
