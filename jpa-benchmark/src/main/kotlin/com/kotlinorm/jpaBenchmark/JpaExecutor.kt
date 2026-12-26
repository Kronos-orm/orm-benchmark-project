package com.kotlinorm.jpaBenchmark

import com.kotlinorm.BenchmarkExecutor
import com.kotlinorm.FixtureRow
import com.kotlinorm.jpaBenchmark.pojo.User
import jakarta.persistence.criteria.CriteriaBuilder
import jakarta.persistence.criteria.Root
import jakarta.persistence.criteria.Selection
import org.hibernate.SessionFactory
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistry
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import javax.sql.DataSource
import kotlin.reflect.KProperty1

class JpaExecutor : BenchmarkExecutor {
    private lateinit var registry: StandardServiceRegistry
    private lateinit var factory: SessionFactory
    private var users: List<User> = emptyList()

    override fun init(dataSource: DataSource) {
        registry = StandardServiceRegistryBuilder().applySettings(mapOf(
            "hibernate.connection.datasource" to dataSource,
            // Resolve the dialect from JDBC metadata during factory creation.
            "hibernate.hbm2ddl.auto" to "validate",
            "hibernate.show_sql" to false,
            "hibernate.format_sql" to false,
            "hibernate.generate_statistics" to false,
            "hibernate.cache.use_second_level_cache" to false,
            "hibernate.cache.use_query_cache" to false,
            "hibernate.jdbc.batch_size" to 0,
            "hibernate.jdbc.time_zone" to "UTC"
        )).build()
        try {
            factory = MetadataSources(registry).addAnnotatedClass(User::class.java)
                .buildMetadata().buildSessionFactory()
        } catch (failure: Throwable) {
            StandardServiceRegistryBuilder.destroy(registry)
            throw failure
        }
    }

    /** Build each projection over the same half-open range in a fresh persistence context. */
    private inline fun <R : Any> queryUsers(
        firstId: Int,
        rowCount: Int,
        resultType: Class<R>,
        projection: (CriteriaBuilder, Root<User>) -> Selection<out R>
    ): List<R> = factory.openSession().use { session ->
        val cb: CriteriaBuilder = session.criteriaBuilder
        val query = cb.createQuery(resultType)
        val user = query.from(User::class.java)
        val id = user.get<Int>(User::id.name)
        val first = cb.parameter(Int::class.javaObjectType, "first")
        val end = cb.parameter(Int::class.javaObjectType, "end")
        query.select(projection(cb, user))
            .where(cb.ge(id, first), cb.lt(id, end))
            .orderBy(cb.asc(id))
        session.createQuery(query).setParameter(first, firstId).setParameter(end, firstId + rowCount).resultList
    }

    override fun queryEntities(firstId: Int, rowCount: Int): List<Any> =
        queryUsers(firstId, rowCount, User::class.java) { _, user -> user }

    /** Hibernate uses these selection aliases as the keys of its native map projection. */
    private fun <T> Root<User>.column(property: KProperty1<User, T>): Selection<T> =
        get<T>(property.name).alias(property.name)

    @Suppress("UNCHECKED_CAST")
    override fun queryMaps(firstId: Int, rowCount: Int): List<Map<String, Any?>> =
        queryUsers(firstId, rowCount, Map::class.java) { cb, user ->
            cb.construct(
                Map::class.java,
                user.column(User::id), user.column(User::uid), user.column(User::name),
                user.column(User::age), user.column(User::sex), user.column(User::height),
                user.column(User::weight), user.column(User::score), user.column(User::salary),
                user.column(User::birthday), user.column(User::email), user.column(User::address),
                user.column(User::comment), user.column(User::version), user.column(User::deleted),
                user.column(User::createTime), user.column(User::updateTime)
            )
        } as List<Map<String, Any?>>

    override fun queryNames(firstId: Int, rowCount: Int): List<String> =
        queryUsers(firstId, rowCount, String::class.java) { _, user -> user.get<String>(User::name.name) }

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

    override fun insertTransaction(): Int = factory.openSession().use { session ->
        val transaction = session.beginTransaction()
        try {
            users.forEach(session::persist)
            session.flush()
            transaction.commit()
            users.size
        } catch (failure: Throwable) {
            if (transaction.isActive) transaction.rollback()
            throw failure
        }
    }

    override fun close() {
        try { if (::factory.isInitialized) factory.close() }
        finally { if (::registry.isInitialized) StandardServiceRegistryBuilder.destroy(registry) }
        users = emptyList()
    }
}
