/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.utility.functions.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.ExposedSavepoint
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.statements.api.ExposedConnection
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.sql.Connection
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

private const val DEFAULT_RETRY_ATTEMPTS = 3
private const val BASE_RETRY_DELAY_MS = 25L
private const val RETRY_JITTER_BOUND_MS = 26L
private const val MAX_RETRY_SHIFT = 10
private val RETRYABLE_SQL_STATES = setOf("40001", "40P01", "55P03")
private const val SET_SESSION_TIMEOUTS_SQL =
    "SELECT set_config('statement_timeout', ?, true), " +
        "set_config('lock_timeout', ?, true), " +
        "set_config('idle_in_transaction_session_timeout', ?, true), " +
        "set_config('transaction_timeout', ?, true)"

/**
 * Atomic transaction boundary for the service layer. Repository methods that call
 * `suspendTransaction` themselves join an active outer transaction (Exposed reuses
 * it on the same coroutine), so nesting inside [transactional] is safe.
 * This is the transaction boundary used by application services.
 */
interface TransactionalRunner {
    suspend fun <T> transactional(block: suspend () -> T): T

    /**
     * Runs [block] in a transaction, retrying transient PostgreSQL concurrency failures (`40001`,
     * `40P01`, `55P03`) at the outermost transaction boundary up to [maxAttempts] total attempts.
     */
    suspend fun <T> transactionalRetrying(
        maxAttempts: Int = DEFAULT_RETRY_ATTEMPTS,
        block: suspend () -> T,
    ): T {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        return transactional(block)
    }

    /**
     * Isolates [block]'s database writes within the currently active transaction. Database-backed
     * runners must roll back to the savepoint before rethrowing a failure; non-persistent test
     * runners may execute the block directly.
     */
    suspend fun <T> savepoint(block: suspend () -> T): T = block()

    /**
     * Runs a read-only unit of work against one PostgreSQL REPEATABLE READ snapshot.
     * Call this at the outer transaction boundary; an existing transaction cannot be upgraded.
     */
    suspend fun <T> transactionalReadOnlySnapshot(block: suspend () -> T): T =
        error("This transaction runner does not support read-only snapshot transactions")

    /**
     * Runs [block] as one unit of work and either commits or explicitly rolls back while returning its value.
     * [TransactionOutcome.Rollback] aborts the full active transaction; use this only at the owning boundary,
     * not to emulate a nested savepoint.
     */
    suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T
}

/** The outer transaction must abort because a savepoint could not be established or recovered. */
class TransactionSavepointFailure(
    cause: Throwable,
    recoveryFailure: Throwable? = null,
) : IllegalStateException("The transaction could not be safely recovered to its savepoint", cause) {
    init {
        recoveryFailure?.let(::addSuppressed)
    }
}

/** Explicit commit decision for a result-returning transaction. */
sealed interface TransactionOutcome<out T> {
    /** The value returned to the caller whether the transaction commits or rolls back. */
    val value: T

    /** Commits the transaction and returns [value]. */
    data class Commit<T>(
        override val value: T,
    ) : TransactionOutcome<T>

    /** Rolls back the transaction and returns [value]. */
    data class Rollback<T>(
        override val value: T,
    ) : TransactionOutcome<T>
}

/** Per-transaction PostgreSQL timeout limits in milliseconds, applied via `SET LOCAL`. */
data class SessionTimeouts(
    /** Maximum duration for a single SQL statement. */
    val statementTimeoutMs: Int,
    /** Maximum time spent waiting for a database lock. */
    val lockTimeoutMs: Int,
    /** Maximum idle duration inside an open transaction. */
    val idleInTransactionTimeoutMs: Int,
    /** Maximum total duration for an entire transaction. */
    val transactionTimeoutMs: Int,
) {
    init {
        require(statementTimeoutMs > 0) { "statementTimeoutMs must be greater than zero" }
        require(lockTimeoutMs > 0) { "lockTimeoutMs must be greater than zero" }
        require(idleInTransactionTimeoutMs > 0) { "idleInTransactionTimeoutMs must be greater than zero" }
        require(transactionTimeoutMs > 0) { "transactionTimeoutMs must be greater than zero" }
    }
}

/** Converts [AppConfig.Database] timeout settings into [SessionTimeouts]. */
fun AppConfig.Database.toSessionTimeouts(): SessionTimeouts =
    SessionTimeouts(
        statementTimeoutMs = statementTimeoutMs,
        lockTimeoutMs = lockTimeoutMs,
        idleInTransactionTimeoutMs = idleInTransactionTimeoutMs,
        transactionTimeoutMs = transactionTimeoutMs,
    )

/** Applies `SET LOCAL` statement/lock/idle/transaction timeouts inside the active transaction. */
@Suppress("CommandInjection")
internal fun SessionTimeouts?.applyInCurrentTransaction() {
    // The SQL text is a fixed parameterized statement; every timeout is a bound argument.
    val timeouts = this ?: return
    TransactionManager.current().exec(
        stmt = SET_SESSION_TIMEOUTS_SQL,
        args =
            listOf(
                VarCharColumnType() to "${timeouts.statementTimeoutMs}ms",
                VarCharColumnType() to "${timeouts.lockTimeoutMs}ms",
                VarCharColumnType() to "${timeouts.idleInTransactionTimeoutMs}ms",
                VarCharColumnType() to "${timeouts.transactionTimeoutMs}ms",
            ),
        explicitStatementType = StatementType.SELECT,
    ) { resultSet ->
        resultSet.next()
    }
}

/** Implements [TransactionalRunner] with Exposed's coroutine-aware JDBC transaction. */
class ExposedTransactionalRunner(
    private val database: Database,
    private val databaseDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionTimeouts: SessionTimeouts? = null,
) : TransactionalRunner {
    private val savepointSequence = AtomicLong()

    override suspend fun <T> transactional(block: suspend () -> T): T =
        withContext(databaseDispatcher) {
            val isOuterTransaction = TransactionManager.currentOrNull() == null
            suspendTransaction(db = database) {
                if (isOuterTransaction) sessionTimeouts.applyInCurrentTransaction()
                block()
            }
        }

    override suspend fun <T> transactionalRetrying(
        maxAttempts: Int,
        block: suspend () -> T,
    ): T =
        executeRetryingTransaction(
            maxAttempts = maxAttempts,
            isTransactionActive = { TransactionManager.currentOrNull() != null },
            delayMillis = ::delay,
        ) {
            transactional(block)
        }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun <T> savepoint(block: suspend () -> T): T {
        val transaction =
            runSuspendCatching { TransactionManager.current() }
                .getOrThrow { failure -> TransactionSavepointFailure(failure) }
        val connection = transaction.connection
        val savepoint =
            runSuspendCatching { connection.setSavepoint("mozgobolt_${savepointSequence.incrementAndGet()}") }
                .getOrThrow { failure -> TransactionSavepointFailure(failure) }

        val result =
            try {
                block()
            } catch (failure: Throwable) {
                rollbackToSavepoint(connection, savepoint, failure)
                throw failure
            }

        try {
            connection.releaseSavepoint(savepoint)
        } catch (failure: Throwable) {
            rollbackToSavepoint(connection, savepoint, failure)
            throw failure
        }
        return result
    }

    override suspend fun <T> transactionalReadOnlySnapshot(block: suspend () -> T): T =
        withContext(databaseDispatcher) {
            check(TransactionManager.currentOrNull() == null) {
                "transactionalReadOnlySnapshot must be called at the outer transaction boundary"
            }
            suspendTransaction(
                db = database,
                transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ,
                readOnly = true,
            ) {
                sessionTimeouts.applyInCurrentTransaction()
                block()
            }
        }

    override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
        withContext(databaseDispatcher) {
            val isOuterTransaction = TransactionManager.currentOrNull() == null
            suspendTransaction(db = database) {
                if (isOuterTransaction) sessionTimeouts.applyInCurrentTransaction()
                when (val outcome = block()) {
                    is TransactionOutcome.Commit -> {
                        outcome.value
                    }

                    is TransactionOutcome.Rollback -> {
                        rollback()
                        outcome.value
                    }
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun rollbackToSavepoint(
        connection: ExposedConnection<*>,
        savepoint: ExposedSavepoint,
        originalFailure: Throwable,
    ) {
        try {
            connection.rollback(savepoint)
            connection.releaseSavepoint(savepoint)
        } catch (recoveryFailure: Throwable) {
            throw selectRollbackFailure(originalFailure, recoveryFailure)
        }
    }
}

private fun selectRollbackFailure(
    originalFailure: Throwable,
    recoveryFailure: Throwable,
): Throwable =
    when {
        originalFailure.isUncapturable() -> {
            originalFailure.addSuppressed(recoveryFailure)
            originalFailure
        }

        recoveryFailure.isUncapturable() -> {
            recoveryFailure.addSuppressed(originalFailure)
            recoveryFailure
        }

        else -> {
            TransactionSavepointFailure(originalFailure, recoveryFailure)
        }
    }

internal suspend fun <T> executeRetryingTransaction(
    maxAttempts: Int,
    isTransactionActive: () -> Boolean,
    delayMillis: suspend (Long) -> Unit,
    attemptBlock: suspend () -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    if (isTransactionActive()) return attemptBlock()

    var attempt = 1
    var outcome = runSuspendCatching { attemptBlock() }
    while (shouldRetryTransaction(outcome, attempt, maxAttempts)) {
        delayMillis(retryDelayMillis(attempt))
        attempt++
        outcome = runSuspendCatching { attemptBlock() }
    }
    return outcome.getOrThrow { it }
}

private fun <T> shouldRetryTransaction(
    outcome: AppResult<T, Throwable>,
    attempt: Int,
    maxAttempts: Int,
): Boolean {
    if (outcome !is AppResult.Error || attempt >= maxAttempts) return false
    return outcome.errorType.isRetryableSqlState()
}

private fun retryDelayMillis(attempt: Int): Long {
    val shift = (attempt - 1).coerceAtMost(MAX_RETRY_SHIFT)
    return BASE_RETRY_DELAY_MS * (1L shl shift) + Random.nextLong(RETRY_JITTER_BOUND_MS)
}

private fun Throwable.isRetryableSqlState(): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val queue = ArrayDeque<Throwable>()
    if (visited.add(this)) queue.addLast(this)

    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        if (current is SQLException && current.sqlState in RETRYABLE_SQL_STATES) {
            return true
        }
        current.enqueueRelatedThrowables(queue, visited)
    }
    return false
}

private fun Throwable.enqueueRelatedThrowables(
    queue: ArrayDeque<Throwable>,
    visited: MutableSet<Throwable>,
) {
    cause?.let { enqueueIfUnvisited(it, queue, visited) }
    (this as? SQLException)?.nextException?.let { enqueueIfUnvisited(it, queue, visited) }
    suppressedExceptions.forEach { suppressed -> enqueueIfUnvisited(suppressed, queue, visited) }
}

private fun enqueueIfUnvisited(
    throwable: Throwable,
    queue: ArrayDeque<Throwable>,
    visited: MutableSet<Throwable>,
) {
    if (visited.add(throwable)) {
        queue.addLast(throwable)
    }
}

private fun Throwable.isUncapturable(): Boolean = this is CancellationException || this is Error
