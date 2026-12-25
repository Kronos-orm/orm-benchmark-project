package com.kotlinorm.exposedBenchmark

import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import javax.sql.DataSource

/** Each worker registers its own Exposed database. Only the harness owns the pool. */
internal class ExposedSession : AutoCloseable {
    private lateinit var database: Database

    fun connect(source: DataSource) {
        database = Database.connect(
            datasource = source,
            databaseConfig = DatabaseConfig {
                defaultIsolationLevel = Connection.TRANSACTION_READ_COMMITTED
                defaultMaxAttempts = 1
            },
            manager = { db ->
                TransactionManager(db) { connection, tx ->
                    // The harness supplies READ_COMMITTED connections with auto-commit on.
                    if (tx.readOnly) check(connection.autoCommit) else connection.autoCommit = false
                }
            }
        )
    }

    /**
     * Exposed's transaction(readOnly = true) still issues a JDBC commit. Bind the
     * native context explicitly to keep reads in the same auto-commit mode as the
     * other adapters. Materialize the entire result before releasing this scope.
     */
    @OptIn(InternalApi::class)
    fun <T> read(block: () -> T): T {
        val tx = TransactionManager.managerFor(database).newTransaction(readOnly = true)
        try {
            return withThreadLocalTransaction(tx, block)
        } finally {
            try {
                tx.currentStatement?.closeIfPossible()
            } finally {
                try {
                    tx.closeExecutedStatements()
                } finally {
                    tx.close()
                }
            }
        }
    }

    /** Exposed commits once on success and rolls back on failure. */
    fun <T> write(block: () -> T): T = transaction(db = database) { block() }

    override fun close() {
        if (::database.isInitialized) TransactionManager.closeAndUnregister(database)
    }
}
