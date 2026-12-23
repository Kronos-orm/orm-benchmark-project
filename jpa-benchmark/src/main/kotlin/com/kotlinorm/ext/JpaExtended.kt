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
import org.hibernate.Session
import org.hibernate.SessionFactory
import org.hibernate.annotations.Fetch
import org.hibernate.annotations.FetchMode
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistry
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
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
    override fun init(source: DataSource) {
        registry = StandardServiceRegistryBuilder().applySettings(mapOf(
            "hibernate.connection.datasource" to source,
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

    override fun page(offset: Int, size: Int): List<ParentRow> = factory.openSession().use { session ->
        session.createQuery("from JpaBenchParent p order by p.id", JpaBenchParent::class.java)
            .setFirstResult(offset).setMaxResults(size).resultList.map { ParentRow(it.id, it.name) }
    }

    override fun seek(after: Int, size: Int): List<ParentRow> = factory.openSession().use { session ->
        session.createQuery("from JpaBenchParent p where p.id > :cursor order by p.id", JpaBenchParent::class.java)
            .setParameter("cursor", after).setMaxResults(size).resultList.map { ParentRow(it.id, it.name) }
    }

    /** A fresh session forces a primary-key lookup for both an existing and a missing row. */
    override fun byId(id: Int): ParentRow? = factory.openSession().use { session ->
        session.find(JpaBenchParent::class.java, id)?.let { ParentRow(it.id, it.name) }
    }

    /** Bind the complete key set, including misses, as one HQL collection parameter. */
    override fun byIds(ids: List<Int>): List<ParentRow> = factory.openSession().use { session ->
        session.createQuery("from JpaBenchParent p where p.id in (:ids) order by p.id", JpaBenchParent::class.java)
            .setParameterList("ids", ids).resultList.map { ParentRow(it.id, it.name) }
    }

    /** Hibernate applies the row window through the active SQL dialect after filtering and sorting. */
    override fun filtered(first: Int, end: Int, offset: Int, size: Int): List<ParentRow> =
        factory.openSession().use { session ->
            session.createQuery(
                "from JpaBenchParent p where p.id >= :lo and p.id < :hi order by p.id desc",
                JpaBenchParent::class.java
            ).setParameter("lo", first).setParameter("hi", end)
                .setFirstResult(offset).setMaxResults(size).resultList.map { ParentRow(it.id, it.name) }
        }

    override fun countChildren(first: Int, end: Int): Long = factory.openSession().use { session ->
        session.createQuery(
            "select count(c.id) from JpaBenchChild c where c.parentId >= :lo and c.parentId < :hi",
            Long::class.javaObjectType
        ).setParameter("lo", first).setParameter("hi", end).singleResult
    }

    /** Project the ordered server-side groups directly into the shared (Int, Long) result. */
    override fun grouped(first: Int, end: Int): List<ChildCount> = factory.openSession().use { session ->
        session.createQuery(
            "select new com.kotlinorm.ChildCount(c.parentId, count(c.id)) from JpaBenchChild c " +
                "where c.parentId >= :lo and c.parentId < :hi group by c.parentId order by c.parentId",
            ChildCount::class.java
        ).setParameter("lo", first).setParameter("hi", end).resultList
    }

    /** Hibernate removes duplicate roots from the fetch join. Collection ordering comes from @OrderBy. */
    override fun join(first: Int, end: Int): List<ParentGraph> =
        graph("from JpaBenchParent p inner join fetch p.children", first, end)

    /** The unjoined query uses the mapped subselect fetch policy when the first collection is read. */
    override fun load(first: Int, end: Int): List<ParentGraph> =
        graph("from JpaBenchParent p", first, end)

    /** Materialize all children before closing the session, including the lazy collection load. */
    private fun graph(from: String, first: Int, end: Int): List<ParentGraph> = factory.openSession().use { session ->
        session.createQuery("$from where p.id >= :lo and p.id < :hi order by p.id", JpaBenchParent::class.java)
            .setParameter("lo", first).setParameter("hi", end).resultList.map { parent ->
                ParentGraph(ParentRow(parent.id, parent.name), parent.children.map { ChildRow(it.id, it.parentId, it.name) })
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
        session.createMutationQuery("update JpaBenchParent p set p.name = :text where p.id >= :lo and p.id < :hi")
            .setParameter("text", value).setParameter("lo", first).setParameter("hi", end).executeUpdate()
    }

    override fun delete(first: Int, end: Int): Int = transaction { session ->
        session.createMutationQuery("delete from JpaBenchParent p where p.id >= :lo and p.id < :hi")
            .setParameter("lo", first).setParameter("hi", end).executeUpdate()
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
