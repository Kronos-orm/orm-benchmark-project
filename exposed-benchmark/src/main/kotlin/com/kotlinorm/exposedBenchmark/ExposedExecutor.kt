package com.kotlinorm.exposedBenchmark

import com.kotlinorm.BenchmarkExecutor
import com.kotlinorm.FixtureRow
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.javatime.date
import org.jetbrains.exposed.v1.javatime.datetime
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import javax.sql.DataSource

/** All 17 values, including the primary key and timestamps, come from the fixture. */
private object Users : Table("tb_user") {
    val id = integer("id")
    val uid = long("uid")
    val name = varchar("name", 64)
    val age = integer("age")
    val sex = bool("sex")
    val height = float("height")
    val weight = float("weight")
    val score = double("score")
    val salary = decimal("salary", 18, 2)
    val birthday = date("birthday")
    val email = varchar("email", 128)
    val address = varchar("address", 160)
    val comment = binary("comment", 128)
    val version = integer("version")
    val deleted = bool("deleted")
    val createTime = datetime("create_time")
    val updateTime = datetime("update_time")
    override val primaryKey = PrimaryKey(id)
}

class ExposedExecutor : BenchmarkExecutor {
    private val session = ExposedSession()
    private var pending = emptyList<FixtureRow>()

    override fun init(dataSource: DataSource) = session.connect(dataSource)

    private fun range(first: Int, size: Int) = (Users.id greaterEq first) and (Users.id less first + size)

    /** Decode every column via its Exposed type before leaving the read context. */
    private fun entity(row: ResultRow) = FixtureRow(
        id = row[Users.id],
        uid = row[Users.uid],
        name = row[Users.name],
        age = row[Users.age],
        sex = row[Users.sex],
        height = row[Users.height],
        weight = row[Users.weight],
        score = row[Users.score],
        salary = row[Users.salary],
        birthday = row[Users.birthday],
        email = row[Users.email],
        address = row[Users.address],
        comment = row[Users.comment],
        version = row[Users.version],
        deleted = row[Users.deleted],
        createTime = row[Users.createTime],
        updateTime = row[Users.updateTime]
    )

    override fun queryEntities(firstId: Int, rowCount: Int): List<Any> = session.read {
        Users.selectAll().where { range(firstId, rowCount) }
            .orderBy(Users.id, SortOrder.ASC).map(::entity)
    }

    override fun queryMaps(firstId: Int, rowCount: Int): List<Map<String, Any?>> = session.read {
        Users.selectAll().where { range(firstId, rowCount) }
            .orderBy(Users.id, SortOrder.ASC)
            .map { row -> Users.columns.associate { column -> column.name to row[column] } }
    }

    override fun queryNames(firstId: Int, rowCount: Int): List<String> = session.read {
        Users.select(Users.name).where { range(firstId, rowCount) }
            .orderBy(Users.id, SortOrder.ASC).map { it[Users.name] }
    }

    override fun prepareInsert(rows: List<FixtureRow>) {
        pending = rows.toList()
    }

    /** One statement per row in one transaction. The separate batch scenario uses batchInsert. */
    override fun insertTransaction(): Int = session.write {
        pending.sumOf { row ->
            Users.insert {
                it[Users.id] = row.id
                it[Users.uid] = row.uid
                it[Users.name] = row.name
                it[Users.age] = row.age
                it[Users.sex] = row.sex
                it[Users.height] = row.height
                it[Users.weight] = row.weight
                it[Users.score] = row.score
                it[Users.salary] = row.salary
                it[Users.birthday] = row.birthday
                it[Users.email] = row.email
                it[Users.address] = row.address
                it[Users.comment] = row.comment
                it[Users.version] = row.version
                it[Users.deleted] = row.deleted
                it[Users.createTime] = row.createTime
                it[Users.updateTime] = row.updateTime
            }.insertedCount
        }
    }

    override fun close() {
        pending = emptyList()
        session.close()
    }
}
