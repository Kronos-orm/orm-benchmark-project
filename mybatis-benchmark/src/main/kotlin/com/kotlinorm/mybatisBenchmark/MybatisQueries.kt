package com.kotlinorm.mybatisBenchmark

import com.baomidou.mybatisplus.annotation.IdType
import com.baomidou.mybatisplus.annotation.TableId
import com.baomidou.mybatisplus.annotation.TableName
import com.baomidou.mybatisplus.core.mapper.BaseMapper
import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ParentRow
import org.apache.ibatis.annotations.SelectProvider
import org.mybatis.dynamic.sql.SqlBuilder.count
import org.mybatis.dynamic.sql.SqlBuilder.isEqualTo
import org.mybatis.dynamic.sql.SqlBuilder.isGreaterThan
import org.mybatis.dynamic.sql.SqlBuilder.isGreaterThanOrEqualTo
import org.mybatis.dynamic.sql.SqlBuilder.isLessThan
import org.mybatis.dynamic.sql.SqlBuilder.select
import org.mybatis.dynamic.sql.SqlBuilder.sortColumn
import org.mybatis.dynamic.sql.SqlTable
import org.mybatis.dynamic.sql.render.RenderingStrategies.MYBATIS3
import org.mybatis.dynamic.sql.select.render.SelectStatementProvider
import org.mybatis.dynamic.sql.util.SqlProviderAdapter
import java.sql.JDBCType

@TableName("bench_parent")
class ParentRecord(@TableId(type = IdType.INPUT) var id: Int = 0, var name: String = "") {
    fun row() = ParentRow(id, name)
}

@TableName("bench_child")
class ChildRecord(@TableId(type = IdType.INPUT) var id: Int = 0, var parentId: Int = 0, var name: String = "") {
    fun row() = ChildRow(id, parentId, name)
}

data class JoinedParentChild(val id: Int, val name: String, val childId: Int, val childName: String)

interface ChildMapper : BaseMapper<ChildRecord> {
    @SelectProvider(type = SqlProviderAdapter::class, method = "select")
    fun groups(query: SelectStatementProvider): List<ChildCount>
}

interface ParentMapper : BaseMapper<ParentRecord> {
    @SelectProvider(type = SqlProviderAdapter::class, method = "select")
    fun rows(query: SelectStatementProvider): List<ParentRow>

    @SelectProvider(type = SqlProviderAdapter::class, method = "select")
    fun joined(query: SelectStatementProvider): List<JoinedParentChild>
}

/** Only table and column metadata are shared. Build the query and bind values inside each call. */
private object Parents : SqlTable("bench_parent") {
    val id = column<Int>("id", JDBCType.INTEGER)
    val name = column<String>("name", JDBCType.VARCHAR)
}

private object Children : SqlTable("bench_child") {
    val id = column<Int>("id", JDBCType.INTEGER)
    val parentId = column<Int>("parent_id", JDBCType.INTEGER)
    val name = column<String>("name", JDBCType.VARCHAR)
}

/** Dynamic SQL accepts arbitrary offsets, including offsets not divisible by the page size. */
internal fun parentPage(offset: Int, size: Int) =
    select(Parents.id, Parents.name).from(Parents)
        .orderBy(Parents.id).limit(size.toLong()).offset(offset.toLong())
        .build().render(MYBATIS3)

internal fun parentSeek(after: Int, size: Int) =
    select(Parents.id, Parents.name).from(Parents)
        .where(Parents.id, isGreaterThan(after))
        .orderBy(Parents.id).limit(size.toLong())
        .build().render(MYBATIS3)

internal fun filteredParents(first: Int, end: Int, offset: Int, size: Int) =
    select(Parents.id, Parents.name).from(Parents)
        .where(Parents.id, isGreaterThanOrEqualTo(first))
        .and(Parents.id, isLessThan(end))
        .orderBy(Parents.id.descending()).limit(size.toLong()).offset(offset.toLong())
        .build().render(MYBATIS3)

internal fun childGroups(first: Int, end: Int) =
    select(Children.parentId, count().`as`("count")).from(Children)
        .where(Children.parentId, isGreaterThanOrEqualTo(first))
        .and(Children.parentId, isLessThan(end))
        .groupBy(Children.parentId).orderBy(Children.parentId)
        .build().render(MYBATIS3)

/** Qualify both id columns to avoid ambiguous ORDER BY names in the joined projection. */
internal fun parentJoin(first: Int, end: Int) =
    select(Parents.id, Parents.name, Children.id.`as`("childId"), Children.name.`as`("childName"))
        .from(Parents, "p").join(Children, "c").on(Children.parentId, isEqualTo<Int>(Parents.id))
        .where(Parents.id, isGreaterThanOrEqualTo(first))
        .and(Parents.id, isLessThan(end))
        .orderBy(sortColumn("p", Parents.id), sortColumn("c", Children.id))
        .build().render(MYBATIS3)
