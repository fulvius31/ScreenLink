package com.sangiorgisrl.screenlink.data

import androidx.room.withTransaction

/**
 * Runs a group of Room writes atomically.
 *
 * The repository is constructed with plain DAOs in unit tests, so production supplies
 * the Room-backed implementation while the tests keep the direct runner. Keeping this
 * seam here means a save can update the connection row and its key links in one
 * transaction without making the repository depend on Android's database classes.
 */
interface TransactionRunner {
    suspend fun <T> inTransaction(block: suspend () -> T): T
}

object DirectTransactionRunner : TransactionRunner {
    override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
}

class RoomTransactionRunner(
    private val database: ConnectionDatabase,
) : TransactionRunner {
    override suspend fun <T> inTransaction(block: suspend () -> T): T =
        database.withTransaction { block() }
}
