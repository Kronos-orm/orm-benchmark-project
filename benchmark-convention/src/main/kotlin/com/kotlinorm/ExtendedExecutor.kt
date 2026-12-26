package com.kotlinorm

import javax.sql.DataSource

data class ParentRow(val id: Int, val name: String)
data class ChildRow(val id: Int, val parentId: Int, val name: String)
data class ParentGraph(val parent: ParentRow, val children: List<ChildRow>)

/** One executor per worker, one shared pool. No cached results. All ranges are [first, end). */
interface ExtendedExecutor : AutoCloseable {
    fun init(dataSource: DataSource)
    /** SELECT id,name ORDER BY id ASC LIMIT size OFFSET offset. */
    fun page(offset: Int, size: Int): List<ParentRow>
    /** SELECT id,name WHERE id > after ORDER BY id ASC LIMIT size. */
    fun seek(after: Int, size: Int): List<ParentRow>
    /** One inner join returning both sides; parent range and ORDER BY parent.id, child.id. */
    fun join(first: Int, end: Int): List<ParentGraph>
    /** Load the same graph via relationships or two set queries (second using IN). Return sorted by both ids. */
    fun load(first: Int, end: Int): List<ParentGraph>
    /** One SELECT id,name FROM bench_parent WHERE id = ? for both hits and misses. */
    fun byId(id: Int): ParentRow?
    /** One SELECT id,name WHERE id IN (...) ORDER BY id, including nonexistent inputs. */
    fun byIds(ids: List<Int>): List<ParentRow>
    /** Filter id in [first,end), ORDER BY id DESC LIMIT size OFFSET offset in SQL. */
    fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow>
    /** One server-side COUNT(*) or COUNT(id) over parent_id in [first,end) on bench_child. */
    fun countChildren(first: Int, end: Int): Long
    /** One SELECT parent_id,COUNT(*) or COUNT(id), same predicate GROUP BY parent_id ORDER BY parent_id. */
    fun grouped(first: Int, end: Int): List<ChildCount>
    /** Prepare assigned-ID native inputs outside timing. */
    fun prepare(rows: List<ParentRow>)
    /** One transaction, one JDBC batch or multi-values statement; specify strategy in handoff. */
    fun batch()
    /** One transactional bulk UPDATE bench_parent SET name = value WHERE id >= first AND id < end. */
    fun update(first: Int, end: Int, value: String): Int
    /** One transactional bulk DELETE on the same range. */
    fun delete(first: Int, end: Int): Int
    override fun close()
}

/** One ordered group from a server-side COUNT. */
data class ChildCount(val parentId: Int, val count: Long)
