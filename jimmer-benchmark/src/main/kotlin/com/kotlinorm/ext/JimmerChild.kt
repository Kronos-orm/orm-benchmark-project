package com.kotlinorm.ext

import org.babyfish.jimmer.sql.*

@Entity
@Table(name = "bench_child")
interface JimmerChild {
    @Id
    val id: Int
    val name: String

    @ManyToOne
    @JoinColumn(name = "parent_id")
    val parent: JimmerParent
}
