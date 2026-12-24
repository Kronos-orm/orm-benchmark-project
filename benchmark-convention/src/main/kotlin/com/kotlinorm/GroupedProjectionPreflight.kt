package com.kotlinorm

/** Optional untimed correctness check for adapter-specific grouped projection paths. */
interface GroupedProjectionPreflight {
    /** Compare the adapter's candidate projection with its established mapping path. */
    fun verifyGroupedProjection(first: Int, end: Int)

    /** Verify the distinction between an empty result and a single SQL NULL aggregate. */
    fun verifyNullableAggregate()

    /** Verify that an aborted range update does not persist its changed values. */
    fun verifyRangeRollback()
}
