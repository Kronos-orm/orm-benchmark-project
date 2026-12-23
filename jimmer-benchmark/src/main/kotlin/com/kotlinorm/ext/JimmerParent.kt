package com.kotlinorm.ext

import org.babyfish.jimmer.sql.*

/** The association is loaded only when the graph query explicitly requests it. */
@Entity
@Table(name = "bench_parent")
interface JimmerParent {
    @Id
    val id: Int
    val name: String

    @OneToMany(mappedBy = "parent", orderedProps = [OrderedProp("id")])
    val children: List<JimmerChild>
}
