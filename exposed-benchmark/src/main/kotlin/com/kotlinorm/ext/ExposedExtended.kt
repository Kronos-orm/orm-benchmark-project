package com.kotlinorm.ext

import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import com.kotlinorm.exposedBenchmark.ExposedSession
import org.jetbrains.exposed.v1.core.Count
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import javax.sql.DataSource

private object ExposedParents : Table("bench_parent") {
    val id = integer("id")
    val name = varchar("name", 80)
    override val primaryKey = PrimaryKey(id)

    fun row(result: ResultRow) = ParentRow(result[id], result[name])

    fun range(first: Int, end: Int) = (id greaterEq first) and (id less end)
}

private object ExposedChildren : Table("bench_child") {
    val id = integer("id")
    val parentId = integer("parent_id")
    val name = varchar("name", 80)
    override val primaryKey = PrimaryKey(id)

    fun row(result: ResultRow) = ChildRow(result[id], result[parentId], result[name])

    fun parentRange(first: Int, end: Int) = (parentId greaterEq first) and (parentId less end)
}

class ExposedExtended : ExtendedExecutor {
    private val session = ExposedSession()
    private var pending = emptyList<ParentRow>()

    override fun init(dataSource: DataSource) = session.connect(dataSource)

    override fun page(offset: Int, size: Int): List<ParentRow> = session.read {
        ExposedParents.selectAll().orderBy(ExposedParents.id)
            .limit(size).offset(offset.toLong()).map(ExposedParents::row)
    }

    override fun seek(after: Int, size: Int): List<ParentRow> = session.read {
        ExposedParents.selectAll().where { ExposedParents.id greater after }
            .orderBy(ExposedParents.id).limit(size).map(ExposedParents::row)
    }

    /** Exposed column identity distinguishes the two id and name pairs in one result set. */
    override fun join(first: Int, end: Int): List<ParentGraph> = session.read {
        val groups = linkedMapOf<ParentRow, MutableList<ChildRow>>()
        ExposedParents.innerJoin(ExposedChildren, { id }, { parentId })
            .selectAll().where { ExposedParents.range(first, end) }
            .orderBy(ExposedParents.id to SortOrder.ASC, ExposedChildren.id to SortOrder.ASC)
            .forEach { result ->
                groups.getOrPut(ExposedParents.row(result)) { mutableListOf() }.add(ExposedChildren.row(result))
            }
        groups.map { (parent, children) -> ParentGraph(parent, children) }
    }

    /** Load one ordered page in two set queries, retaining parents without children. */
    override fun load(first: Int, end: Int): List<ParentGraph> = session.read {
        val parents = ExposedParents.selectAll().where { ExposedParents.range(first, end) }
            .orderBy(ExposedParents.id).map(ExposedParents::row)
        if (parents.isEmpty()) return@read emptyList()

        val ids = parents.map { it.id }
        val children = ExposedChildren.selectAll().where { ExposedChildren.parentId inList ids }
            .orderBy(ExposedChildren.parentId to SortOrder.ASC, ExposedChildren.id to SortOrder.ASC)
            .groupBy({ it[ExposedChildren.parentId] }, ExposedChildren::row)
        parents.map { ParentGraph(it, children[it.id].orEmpty()) }
    }

    override fun byId(id: Int): ParentRow? = session.read {
        ExposedParents.selectAll().where { ExposedParents.id eq id }
            .singleOrNull()?.let(ExposedParents::row)
    }

    override fun byIds(ids: List<Int>): List<ParentRow> = session.read {
        ExposedParents.selectAll().where { ExposedParents.id inList ids }
            .orderBy(ExposedParents.id).map(ExposedParents::row)
    }

    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> = session.read {
        ExposedParents.selectAll().where { ExposedParents.range(first, end) }
            .orderBy(ExposedParents.id, SortOrder.DESC).limit(size).offset(offset.toLong())
            .map(ExposedParents::row)
    }

    override fun countChildren(first: Int, end: Int): Long = session.read {
        val total = Count(ExposedChildren.id)
        ExposedChildren.select(total).where { ExposedChildren.parentRange(first, end) }.single()[total]
    }

    override fun grouped(first: Int, end: Int): List<ChildCount> = session.read {
        val total = Count(ExposedChildren.id)
        ExposedChildren.select(ExposedChildren.parentId, total)
            .where { ExposedChildren.parentRange(first, end) }
            .groupBy(ExposedChildren.parentId).orderBy(ExposedChildren.parentId)
            .map { ChildCount(it[ExposedChildren.parentId], it[total]) }
    }

    override fun prepare(rows: List<ParentRow>) {
        pending = rows.toList()
    }

    /** One JDBC batch of assigned keys. The harness checks every stored value after commit. */
    override fun batch() {
        session.write {
            ExposedParents.batchInsert(pending, useMultiRowValues = false, shouldReturnGeneratedValues = false) { row ->
                this[ExposedParents.id] = row.id
                this[ExposedParents.name] = row.name
            }
        }
    }

    override fun update(first: Int, end: Int, value: String): Int = session.write {
        ExposedParents.update({ ExposedParents.range(first, end) }) { it[ExposedParents.name] = value }
    }

    override fun delete(first: Int, end: Int): Int = session.write {
        ExposedParents.deleteWhere { ExposedParents.range(first, end) }
    }

    override fun close() {
        pending = emptyList()
        session.close()
    }
}
