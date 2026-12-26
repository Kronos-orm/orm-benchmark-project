package com.kotlinorm.kronosBenchmark.pojo

import com.kotlinorm.annotations.Cascade
import com.kotlinorm.annotations.PrimaryKey
import com.kotlinorm.annotations.Table
import com.kotlinorm.interfaces.KPojo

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
