package com.kotlinorm.ext

import com.kotlinorm.ChildCount
import com.kotlinorm.ChildRow
import com.kotlinorm.ExtendedExecutor
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OneToMany
import jakarta.persistence.OrderBy
import jakarta.persistence.Table
import jakarta.persistence.criteria.CriteriaBuilder
import jakarta.persistence.criteria.JoinType
import jakarta.persistence.criteria.Path
import jakarta.persistence.criteria.Predicate
import org.hibernate.Session
import org.hibernate.SessionFactory
import org.hibernate.annotations.Fetch
import org.hibernate.annotations.FetchMode
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistry
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import org.hibernate.query.Query
import javax.sql.DataSource

/** The foreign key belongs to the child. Parent writes never persist, update or delete children. */
@Entity
@Table(name = "bench_parent")
open class JpaBenchParent(
    @field:Id open var id: Int = 0,
    @field:Column(nullable = false, length = 80) open var name: String = ""
) {
    // Accessing the first collection initializes all parents from this query in a second SELECT.
    @field:OneToMany
    @field:JoinColumn(name = "parent_id", insertable = false, updatable = false)
    @field:Fetch(FetchMode.SUBSELECT)
    @field:OrderBy("id ASC")
    open var children: MutableList<JpaBenchChild> = mutableListOf()
}

@Entity
@Table(name = "bench_child")
open class JpaBenchChild(
    @field:Id open var id: Int = 0,
    @field:Column(name = "parent_id", nullable = false) open var parentId: Int = 0,
    @field:Column(nullable = false, length = 80) open var name: String = ""
)

/** Hibernate-backed comparison. Every operation owns a new persistence context. */
class JpaExtended : ExtendedExecutor {
    private lateinit var registry: StandardServiceRegistry
    private lateinit var factory: SessionFactory
    private var inserts: List<JpaBenchParent> = emptyList()

    /**
     * Use the supplied connection pool and validate the shared fixture without schema generation.
     * Keep entity and query caches disabled. Only the explicit batch operation enables batching.
     */
    override fun init(dataSource: DataSource) {
        registry = StandardServiceRegistryBuilder().applySettings(mapOf(
            "hibernate.connection.datasource" to dataSource,
            // Resolve the dialect from JDBC metadata during factory creation.
            "hibernate.hbm2ddl.auto" to "validate",
            "hibernate.cache.use_second_level_cache" to false,
            "hibernate.cache.use_query_cache" to false,
            "hibernate.jdbc.batch_size" to 0,
            "hibernate.jdbc.time_zone" to "UTC"
        )).build()
        try {
            // These mappings belong only to this harness. The original User factory is unaffected.
            factory = MetadataSources(registry)
                .addAnnotatedClass(JpaBenchParent::class.java)
                .addAnnotatedClass(JpaBenchChild::class.java)
                .buildMetadata().buildSessionFactory()
        } catch (failure: Throwable) {
            StandardServiceRegistryBuilder.destroy(registry)
            throw failure
        }
    }

    /** Use the same typed lower and upper parameters for reads and bulk mutations. */
    private fun CriteriaBuilder.range(key: Path<Int>): Predicate = and(
        ge(key, parameter(Int::class.javaObjectType, "lo")),
        lt(key, parameter(Int::class.javaObjectType, "hi"))
    )

    /** Materialize complete parents in a fresh ordered query, with the mapped fetch policy by default. */
    private inline fun Session.parents(
        descending: Boolean = false,
        fetchChildren: Boolean = false,
        predicate: CriteriaBuilder.(Path<Int>) -> Predicate? = { null }
    ): Query<JpaBenchParent> {
        val cb: CriteriaBuilder = criteriaBuilder
        val query = cb.createQuery(JpaBenchParent::class.java)
        val parent = query.from(JpaBenchParent::class.java)
        if (fetchChildren) {
            parent.fetch<JpaBenchParent, JpaBenchChild>(JpaBenchParent::children.name, JoinType.INNER)
        }
        query.select(parent)
        val id = parent.get<Int>(JpaBenchParent::id.name)
        cb.predicate(id)?.let { query.where(it) }
        query.orderBy(if (descending) cb.desc(id) else cb.asc(id))
        return createQuery(query)
    }

    override fun page(offset: Int, size: Int): List<ParentRow> = factory.openSession().use { session ->
        session.parents()
            .setFirstResult(offset).setMaxResults(size).resultList.map { ParentRow(it.id, it.name) }
    }

    override fun seek(after: Int, size: Int): List<ParentRow> = factory.openSession().use { session ->
        session.parents { id ->
            gt(id, parameter(Int::class.javaObjectType, "cursor"))
        }.setParameter("cursor", after).setMaxResults(size).resultList.map { ParentRow(it.id, it.name) }
    }

    /** A fresh session forces a primary-key lookup for both an existing and a missing row. */
    override fun byId(id: Int): ParentRow? = factory.openSession().use { session ->
        session.find(JpaBenchParent::class.java, id)?.let { ParentRow(it.id, it.name) }
    }

    /** Bind the complete key set, including misses, as one collection parameter. */
    override fun byIds(ids: List<Int>): List<ParentRow> = factory.openSession().use { session ->
        session.parents { id ->
            id.`in`(parameter(Collection::class.java, "ids"))
        }.setParameterList("ids", ids).resultList.map { ParentRow(it.id, it.name) }
    }

    /** Hibernate applies the row window through the active SQL dialect after filtering and sorting. */
    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> =
        factory.openSession().use { session ->
            session.parents(descending = true) { id -> range(id) }
                .setParameter("lo", first).setParameter("hi", end)
                .setFirstResult(offset).setMaxResults(size).resultList.map { ParentRow(it.id, it.name) }
        }

    override fun countChildren(first: Int, end: Int): Long = factory.openSession().use { session ->
        val cb: CriteriaBuilder = session.criteriaBuilder
        val query = cb.createQuery(Long::class.javaObjectType)
        val child = query.from(JpaBenchChild::class.java)
        query.select(cb.count(child.get<Int>(JpaBenchChild::id.name)))
            .where(cb.range(child.get<Int>(JpaBenchChild::parentId.name)))
        session.createQuery(query).setParameter("lo", first).setParameter("hi", end).singleResult
    }

    /** Project the ordered server-side groups directly into the shared (Int, Long) result. */
    override fun grouped(first: Int, end: Int): List<ChildCount> = factory.openSession().use { session ->
        val cb: CriteriaBuilder = session.criteriaBuilder
        val query = cb.createQuery(ChildCount::class.java)
        val child = query.from(JpaBenchChild::class.java)
        val parentId = child.get<Int>(JpaBenchChild::parentId.name)
        val count = cb.count(child.get<Int>(JpaBenchChild::id.name))
        query.select(cb.construct(ChildCount::class.java, parentId, count))
            .where(cb.range(parentId)).groupBy(parentId).orderBy(cb.asc(parentId))
        session.createQuery(query).setParameter("lo", first).setParameter("hi", end).resultList
    }

    /** Hibernate removes duplicate roots from the fetch join. Collection ordering comes from @OrderBy. */
    override fun join(first: Int, end: Int): List<ParentGraph> =
        graph(first, end, fetchChildren = true)

    /** The unjoined query uses the mapped subselect fetch policy when the first collection is read. */
    override fun load(first: Int, end: Int): List<ParentGraph> =
        graph(first, end, fetchChildren = false)

    /** Materialize all children before closing the session, including the lazy collection load. */
    private fun graph(first: Int, end: Int, fetchChildren: Boolean): List<ParentGraph> =
        factory.openSession().use { session ->
            session.parents(fetchChildren = fetchChildren) { id -> range(id) }
                .setParameter("lo", first).setParameter("hi", end).resultList.map { parent ->
                    ParentGraph(
                        ParentRow(parent.id, parent.name),
                        parent.children.map { ChildRow(it.id, it.parentId, it.name) }
                    )
                }
        }

    override fun prepare(rows: List<ParentRow>) {
        inserts = rows.map { JpaBenchParent(it.id, it.name) }
    }

    /** Assigned identifiers allow Hibernate to defer all inserts until the transaction flush. */
    override fun batch() = transaction { session ->
        session.setJdbcBatchSize(inserts.size)
        inserts.forEach(session::persist)
        session.flush()
    }

    override fun update(first: Int, end: Int, value: String): Int = transaction { session ->
        val cb: CriteriaBuilder = session.criteriaBuilder
        val update = cb.createCriteriaUpdate(JpaBenchParent::class.java)
        val parent = update.from(JpaBenchParent::class.java)
        update.set<String>(parent.get<String>(JpaBenchParent::name.name), cb.parameter(String::class.java, "text"))
            .where(cb.range(parent.get<Int>(JpaBenchParent::id.name)))
        session.createMutationQuery(update)
            .setParameter("text", value).setParameter("lo", first).setParameter("hi", end).executeUpdate()
    }

    override fun delete(first: Int, end: Int): Int = transaction { session ->
        val cb: CriteriaBuilder = session.criteriaBuilder
        val delete = cb.createCriteriaDelete(JpaBenchParent::class.java)
        val parent = delete.from(JpaBenchParent::class.java)
        delete.where(cb.range(parent.get<Int>(JpaBenchParent::id.name)))
        session.createMutationQuery(delete).setParameter("lo", first).setParameter("hi", end).executeUpdate()
    }

    /**
     * Include begin, flush and commit in each measured operation. Roll back an active transaction
     * on error so the next invocation cannot inherit pending work from the connection pool.
     */
    private fun <T> transaction(action: (Session) -> T): T = factory.openSession().use { session ->
        val tx = session.beginTransaction()
        try {
            val result = action(session)
            tx.commit()
            result
        } catch (failure: Throwable) {
            // Preserve the original failure if the driver already aborted the transaction.
            if (tx.isActive) {
                try { tx.rollback() } catch (rollback: Throwable) { failure.addSuppressed(rollback) }
            }
            throw failure
        }
    }

    override fun close() {
        try { if (::factory.isInitialized) factory.close() }
        finally { if (::registry.isInitialized) StandardServiceRegistryBuilder.destroy(registry) }
        inserts = emptyList()
    }
}
