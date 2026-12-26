package com.kotlinorm.kronosBenchmark

import com.kotlinorm.ChildRow
import com.kotlinorm.ParentGraph
import com.kotlinorm.ParentRow

/** A positional JOIN projection. The physical child FK must be read independently of the parent id. */
internal class JoinedRow(
    val id: Int,
    val name: String,
    val childId: Int,
    val parentId: Int,
    val childName: String
)

/**
 * Fold a result ordered by parent id and child id in a single pass. Each new
 * parent starts a fresh child list. No assumption about the number of rows per
 * parent is required, and both parent and child encounter order are retained.
 * Use only with the ordered inner join below, never for unordered input.
 */
internal fun List<JoinedRow>.orderedGraphs(): List<ParentGraph> {
    val graphs = ArrayList<ParentGraph>()
    var index = 0
    while (index < size) {
        val first = this[index]
        val children = ArrayList<ChildRow>()
        // Consume the complete contiguous group before moving to the next parent.
        do {
            val row = this[index++]
            children.add(ChildRow(row.childId, row.parentId, row.childName))
        } while (index < size && this[index].id == first.id)
        graphs.add(ParentGraph(ParentRow(first.id, first.name), children))
    }
    return graphs
}
