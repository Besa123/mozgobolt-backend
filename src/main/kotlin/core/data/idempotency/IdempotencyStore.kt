/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.data.idempotency.database.IdempotencyKeysTable
import com.mozgobolt.core.database.ChunkedCtidPurgeTable
import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.SessionTimeouts
import com.mozgobolt.core.database.applyInCurrentTransaction
import com.mozgobolt.core.database.deleteChunkedBatchByCtid
import com.mozgobolt.core.database.drainChunkedBatchesAcrossTransactions
import com.mozgobolt.core.utility.functions.runNonCancellableCleanup
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.runSuspendWithFailureCleanup
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.SQLException
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private const val CLAIM_RELEASE_TIMEOUT_WARNING = "Timed out releasing prepared idempotency claim"

internal const val IDEMPOTENCY_LOCK_TIMEOUT_SECONDS = 300L
internal val IDEMPOTENCY_RESPONSE_RETENTION = 24.hours
private val CLAIM_RELEASE_TIMEOUT = 2.seconds
private const val IDEMPOTENCY_LOCK_DOMAIN = "mozgobolt-idempotency-v1:"
private const val FINGERPRINT_HASH_DOMAIN = "idempotency-request-fingerprint-v1:"
private const val ANON_PRINCIPAL_HASH_DOMAIN = "idempotency-anon-principal-v1:"
private const val LOCK_TIMEOUT_SQL = "SELECT set_config('lock_timeout', '2000ms', true)"
private const val SQL_STATE_LOCK_NOT_AVAILABLE = "55P03"
private const val SQL_STATE_QUERY_CANCELED = "57014"
internal const val REQUEST_IN_PROGRESS = "REQUEST_IN_PROGRESS"
internal const val IDEMPOTENCY_KEY_PAYLOAD_MISMATCH = "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD"
internal const val IN_PROGRESS_RETRY_AFTER_SECONDS = 1
private const val EMPTY_HEADERS_JSON = "{}"
private const val PRINCIPAL_SCOPE_MAX_LENGTH = 128
private const val HTTP_METHOD_MAX_LENGTH = 16
private const val ROUTE_TEMPLATE_MAX_LENGTH = 255
private const val IDEMPOTENCY_KEY_MAX_LENGTH = 64
private const val DEFAULT_STATEMENT_TIMEOUT_MS = 15_000
private const val DEFAULT_LOCK_TIMEOUT_MS = 3_000
private const val DEFAULT_IDLE_IN_TRANSACTION_TIMEOUT_MS = 30_000
private const val DEFAULT_TRANSACTION_TIMEOUT_MS = 60_000
private val DEFAULT_IDEMPOTENCY_SESSION_TIMEOUTS =
    SessionTimeouts(
        statementTimeoutMs = DEFAULT_STATEMENT_TIMEOUT_MS,
        lockTimeoutMs = DEFAULT_LOCK_TIMEOUT_MS,
        idleInTransactionTimeoutMs = DEFAULT_IDLE_IN_TRANSACTION_TIMEOUT_MS,
        transactionTimeoutMs = DEFAULT_TRANSACTION_TIMEOUT_MS,
    )
private val IDEMPOTENCY_RECORD_COLUMNS =
    listOf(
        IdempotencyKeysTable.principalScope,
        IdempotencyKeysTable.httpMethod,
        IdempotencyKeysTable.routeTemplate,
        IdempotencyKeysTable.idempotencyKey,
        IdempotencyKeysTable.requestHash,
        IdempotencyKeysTable.status,
        IdempotencyKeysTable.statusCode,
        IdempotencyKeysTable.responseBody,
        IdempotencyKeysTable.responseHeaders,
        IdempotencyKeysTable.createdAt,
        IdempotencyKeysTable.expiresAt,
    )
const val USER_PRINCIPAL_SCOPE_PREFIX = "user:"

/** Returns the canonical `principal_scope` value used for authenticated user idempotency rows. */
fun userPrincipalScope(userId: Long): String = "$USER_PRINCIPAL_SCOPE_PREFIX$userId"

/**
 * Deletes every idempotency record owned by [principalScope] inside the caller's active database
 * transaction. Uses the leading column of `pk_idempotency_keys` and preserves atomicity with
 * account erasure.
 */
fun deleteIdempotencyKeysForPrincipalInCurrentTransaction(principalScope: String): Int =
    IdempotencyKeysTable.deleteWhere { IdempotencyKeysTable.principalScope eq principalScope }

data class IdempotencyScope(
    val principalScope: String,
    val httpMethod: String,
    val routeTemplate: String,
    val key: String,
) {
    init {
        require(principalScope.isNotBlank() && principalScope.length <= PRINCIPAL_SCOPE_MAX_LENGTH) {
            "principalScope must be non-blank and at most $PRINCIPAL_SCOPE_MAX_LENGTH chars"
        }
        require(httpMethod.isNotBlank() && httpMethod.length <= HTTP_METHOD_MAX_LENGTH) {
            "httpMethod must be non-blank and at most $HTTP_METHOD_MAX_LENGTH chars"
        }
        require(routeTemplate.isNotBlank() && routeTemplate.length <= ROUTE_TEMPLATE_MAX_LENGTH) {
            "routeTemplate must be non-blank and at most $ROUTE_TEMPLATE_MAX_LENGTH chars"
        }
        require(key.isNotBlank() && key.length <= IDEMPOTENCY_KEY_MAX_LENGTH) {
            "key must be non-blank and at most $IDEMPOTENCY_KEY_MAX_LENGTH chars"
        }
        require(listOf(principalScope, httpMethod, routeTemplate, key).none { '\u0000' in it }) {
            "Idempotency scope fields must not contain NUL characters"
        }
    }
}

interface IdempotencyStore {
    /**
     * Returns a stable keyed digest of a nonblank canonical fingerprint; raw fingerprints may
     * contain passwords or tokens.
     */
    fun hashFingerprint(requestFingerprint: String): String

    /** Returns a domain-separated keyed digest for an anonymous client's rate-limit/source-IP key. */
    fun hashAnonPrincipal(canonicalSourceIpKey: String): String

    suspend fun find(scope: IdempotencyScope): IdempotencyRecord?

    /**
     * Checks whether a completed response or an in-progress request already owns [scope].
     * This is a read-only preflight for work that must happen outside the idempotency transaction;
     * [execute] still performs the authoritative check under its transaction-scoped lock.
     */
    suspend fun findExecution(
        scope: IdempotencyScope,
        fingerprint: String,
    ): IdempotencyExecution? = find(scope)?.toExecutionIfCurrent(fingerprint, Instant.now())

    suspend fun purgeExpiredRecords(): Int

    /**
     * Purges expired idempotency records while preserving rows whose `principal_scope` is in
     * [excludePrincipalScopes] (used to honor active user legal holds).
     */
    suspend fun purgeExpiredRecords(excludePrincipalScopes: Set<String>): Int =
        if (excludePrincipalScopes.isEmpty()) {
            purgeExpiredRecords()
        } else {
            throw UnsupportedOperationException(
                "This IdempotencyStore does not support legal-hold principal exclusions",
            )
        }

    /**
     * Runs [handler] in the same transaction. Cacheable replay responses are stored atomically with
     * the handler's database writes. A non-cacheable result releases the key for a later retry.
     * A completed result may include a best-effort action that the caller must run only after this
     * method commits; replay results never carry that action. Cached responses expire after
     * [IDEMPOTENCY_RESPONSE_RETENTION].
     */
    suspend fun execute(
        scope: IdempotencyScope,
        fingerprint: String,
        handler: suspend () -> IdempotentResult,
    ): IdempotencyExecution

    /**
     * Atomically claims an in-flight `PENDING` entry before running [prepare] outside any database
     * transaction, then runs [handler] inside the idempotency transaction under that same claim.
     * Any exception or cancellation during [prepare] or [handler] releases the `PENDING` claim.
     */
    suspend fun <T> executePrepared(
        scope: IdempotencyScope,
        fingerprint: String,
        prepare: suspend () -> T,
        handler: suspend (T) -> IdempotentResult,
    ): IdempotencyExecution
}

sealed interface IdempotencyExecution {
    data class Completed(
        val result: IdempotentResult,
        val wasReplayed: Boolean,
    ) : IdempotencyExecution

    data class Rejected(
        val statusCode: Int,
        val error: String,
        val retryAfterSeconds: Int? = null,
    ) : IdempotencyExecution
}

data class IdempotencyRecord(
    val scope: IdempotencyScope,
    val requestHash: String,
    val status: IdempotencyStatus,
    val statusCode: Int,
    val responseBody: String,
    val responseHeaders: Map<String, String> = emptyMap(),
    val createdAt: Instant,
    val expiresAt: Instant,
)

class ExposedIdempotencyStore(
    private val database: Database,
    private val fingerprintSecret: String,
    private val transactionDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionTimeouts: SessionTimeouts = DEFAULT_IDEMPOTENCY_SESSION_TIMEOUTS,
) : IdempotencyStore {
    init {
        require(fingerprintSecret.isNotBlank()) { "Idempotency fingerprint secret must not be blank" }
    }

    override fun hashFingerprint(requestFingerprint: String): String =
        keyedFingerprintHash(fingerprintSecret, requestFingerprint)

    override fun hashAnonPrincipal(canonicalSourceIpKey: String): String =
        keyedHash(fingerprintSecret, ANON_PRINCIPAL_HASH_DOMAIN, canonicalSourceIpKey)

    override suspend fun find(scope: IdempotencyScope): IdempotencyRecord? =
        withDatabaseTransaction {
            findRecord(scope)
        }

    override suspend fun findExecution(
        scope: IdempotencyScope,
        fingerprint: String,
    ): IdempotencyExecution? =
        withDatabaseTransaction {
            val existing = findRecord(scope) ?: return@withDatabaseTransaction null
            existing.toExecutionIfCurrent(fingerprint, PostgresDatabaseClock.now())
        }

    override suspend fun purgeExpiredRecords(): Int = purgeExpiredRecords(emptySet())

    override suspend fun purgeExpiredRecords(excludePrincipalScopes: Set<String>): Int =
        drainChunkedBatchesAcrossTransactions(batchLimit = DEFAULT_PURGE_BATCH_SIZE) {
            withDatabaseTransaction {
                val now = PostgresDatabaseClock.now()
                // Both COMPLETED rows (expires_at = created_at + retention) and PENDING rows
                // (expires_at = created_at + IDEMPOTENCY_LOCK_TIMEOUT_SECONDS) expire via expires_at,
                // allowing PostgreSQL to satisfy the purge with idx_idempotency_keys_expires_at.
                if (excludePrincipalScopes.isEmpty()) {
                    deleteChunkedBatchByCtid(
                        table = ChunkedCtidPurgeTable.IDEMPOTENCY_KEYS,
                        wherePredicateSql = "expires_at <= ?",
                        args = listOf(InstantTimestamptzColumnType() to now),
                    )
                } else {
                    deleteChunkedBatchByCtid(
                        table = ChunkedCtidPurgeTable.IDEMPOTENCY_KEYS,
                        wherePredicateSql = "expires_at <= ? AND NOT (principal_scope = ANY(?::text[]))",
                        args =
                            listOf(
                                InstantTimestamptzColumnType() to now,
                                ArrayColumnType<String, List<String>>(TextColumnType()) to
                                    excludePrincipalScopes.toList(),
                            ),
                    )
                }
            }
        }

    override suspend fun execute(
        scope: IdempotencyScope,
        fingerprint: String,
        handler: suspend () -> IdempotentResult,
    ): IdempotencyExecution =
        withDatabaseTransaction {
            if (!tryAcquireExecutionLock(scope)) {
                return@withDatabaseTransaction IdempotencyExecution.Rejected(
                    statusCode = HttpStatusCode.Conflict.value,
                    error = REQUEST_IN_PROGRESS,
                    retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                )
            }

            val now = PostgresDatabaseClock.now()
            val existingOutcome =
                existingOutcome(
                    scope = scope,
                    fingerprint = fingerprint,
                    existing = findRecord(scope),
                    now = now,
                )
            if (existingOutcome != null) return@withDatabaseTransaction existingOutcome

            if (!tryInsertLock(scope, fingerprint, now)) {
                return@withDatabaseTransaction IdempotencyExecution.Rejected(
                    statusCode = HttpStatusCode.Conflict.value,
                    error = REQUEST_IN_PROGRESS,
                    retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                )
            }

            val result = handler()
            if (result.shouldCacheResponse) {
                val completedAt = PostgresDatabaseClock.now()
                val updated =
                    IdempotencyKeysTable.update(
                        where = { matchesScope(scope) },
                    ) {
                        it[status] = IdempotencyStatus.COMPLETED
                        it[statusCode] = result.statusCode.value
                        it[responseBody] = result.body
                        it[responseHeaders] = Json.encodeToString(result.responseHeaders)
                        it[expiresAt] = completedAt.plus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration())
                    }
                check(updated == 1) { "Idempotency record disappeared before its response was stored" }
            } else {
                TransactionManager.current().rollback()
            }

            IdempotencyExecution.Completed(result = result, wasReplayed = false)
        }

    override suspend fun <T> executePrepared(
        scope: IdempotencyScope,
        fingerprint: String,
        prepare: suspend () -> T,
        handler: suspend (T) -> IdempotentResult,
    ): IdempotencyExecution {
        val claimToken =
            when (val claim = claimPreparedExecution(scope, fingerprint)) {
                is PreparedClaimResult.Existing -> return claim.execution
                is PreparedClaimResult.Claimed -> claim.claimToken
            }

        val outcome =
            runSuspendWithFailureCleanup(
                cleanupTimeout = CLAIM_RELEASE_TIMEOUT,
                onCleanupTimeout = { logger.warn { CLAIM_RELEASE_TIMEOUT_WARNING } },
                onFailureOrCancellation = { releasePreparedClaimQuietly(scope, claimToken) },
            ) {
                val prepared = prepare()
                completeClaimedExecution(scope, fingerprint, claimToken) { handler(prepared) }
            }
        return when (outcome) {
            is ClaimCompletionOutcome.Resolved -> {
                outcome.execution
            }

            is ClaimCompletionOutcome.RolledBack -> {
                runNonCancellableCleanup(
                    timeout = CLAIM_RELEASE_TIMEOUT,
                    onTimeout = { logger.warn { CLAIM_RELEASE_TIMEOUT_WARNING } },
                ) { releasePreparedClaimQuietly(scope, claimToken) }
                outcome.execution
            }

            ClaimCompletionOutcome.LockNotAcquired -> {
                runNonCancellableCleanup(
                    timeout = CLAIM_RELEASE_TIMEOUT,
                    onTimeout = { logger.warn { CLAIM_RELEASE_TIMEOUT_WARNING } },
                ) { releasePreparedClaimQuietly(scope, claimToken) }
                inProgressRejection()
            }
        }
    }

    private suspend fun releasePreparedClaimQuietly(
        scope: IdempotencyScope,
        claimToken: String,
    ) {
        runSuspendCatching {
            releasePreparedClaim(scope, claimToken)
        }.onError { failure ->
            logger.warn {
                "Failed to release prepared idempotency claim (${failure.javaClass.simpleName})"
            }
        }
    }

    private sealed interface PreparedClaimResult {
        data class Claimed(
            val claimToken: String,
        ) : PreparedClaimResult

        data class Existing(
            val execution: IdempotencyExecution,
        ) : PreparedClaimResult
    }

    private sealed interface ClaimCompletionOutcome {
        data class Resolved(
            val execution: IdempotencyExecution,
        ) : ClaimCompletionOutcome

        data class RolledBack(
            val execution: IdempotencyExecution,
        ) : ClaimCompletionOutcome

        data object LockNotAcquired : ClaimCompletionOutcome
    }

    private suspend fun claimPreparedExecution(
        scope: IdempotencyScope,
        fingerprint: String,
    ): PreparedClaimResult =
        withDatabaseTransaction {
            if (!tryAcquireExecutionLock(scope)) {
                return@withDatabaseTransaction PreparedClaimResult.Existing(inProgressRejection())
            }

            val now = PostgresDatabaseClock.now()
            val existing =
                existingOutcome(scope = scope, fingerprint = fingerprint, existing = findRecord(scope), now = now)
            if (existing != null) {
                PreparedClaimResult.Existing(existing)
            } else {
                val claimToken = UUID.randomUUID().toString()
                if (tryInsertLock(scope = scope, fingerprint = fingerprint, createdAt = now, claimToken = claimToken)) {
                    PreparedClaimResult.Claimed(claimToken)
                } else {
                    PreparedClaimResult.Existing(inProgressRejection())
                }
            }
        }

    private suspend fun completeClaimedExecution(
        scope: IdempotencyScope,
        fingerprint: String,
        claimToken: String,
        handler: suspend () -> IdempotentResult,
    ): ClaimCompletionOutcome =
        withDatabaseTransaction {
            if (!acquireExecutionLock(scope)) {
                return@withDatabaseTransaction ClaimCompletionOutcome.LockNotAcquired
            }

            val now = PostgresDatabaseClock.now()
            val existing = findRecord(scope)
            val isPendingClaimOwner =
                existing != null && existing.status == IdempotencyStatus.PENDING && existing.responseBody == claimToken
            when {
                existing == null -> {
                    ClaimCompletionOutcome.Resolved(inProgressRejection())
                }

                !isPendingClaimOwner -> {
                    val otherOutcome = existing.toExecutionIfCurrent(fingerprint, now) ?: inProgressRejection()
                    ClaimCompletionOutcome.Resolved(otherOutcome)
                }

                existing.isExpired(now) -> {
                    IdempotencyKeysTable.deleteWhere { matchesPendingClaim(scope, claimToken) }
                    ClaimCompletionOutcome.Resolved(inProgressRejection())
                }

                else -> {
                    val result = handler()
                    if (result.shouldCacheResponse) {
                        persistClaimedResult(scope, claimToken, result)
                        ClaimCompletionOutcome.Resolved(
                            IdempotencyExecution.Completed(result = result, wasReplayed = false),
                        )
                    } else {
                        TransactionManager.current().rollback()
                        ClaimCompletionOutcome.RolledBack(
                            IdempotencyExecution.Completed(result = result, wasReplayed = false),
                        )
                    }
                }
            }
        }

    private fun persistClaimedResult(
        scope: IdempotencyScope,
        claimToken: String,
        result: IdempotentResult,
    ) {
        val completedAt = PostgresDatabaseClock.now()
        val updated =
            IdempotencyKeysTable.update(where = { matchesPendingClaim(scope, claimToken) }) {
                it[status] = IdempotencyStatus.COMPLETED
                it[statusCode] = result.statusCode.value
                it[responseBody] = result.body
                it[responseHeaders] = Json.encodeToString(result.responseHeaders)
                it[expiresAt] = completedAt.plus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration())
            }
        check(updated == 1) { "Idempotency claim disappeared before its response was stored" }
    }

    private suspend fun releasePreparedClaim(
        scope: IdempotencyScope,
        claimToken: String,
    ) {
        withDatabaseTransaction {
            IdempotencyKeysTable.deleteWhere { matchesPendingClaim(scope, claimToken) }
        }
    }

    private suspend fun <T> withDatabaseTransaction(block: suspend () -> T): T =
        withContext(transactionDispatcher) {
            check(TransactionManager.currentOrNull() == null) {
                "ExposedIdempotencyStore must run at the outer transaction boundary"
            }
            suspendTransaction(db = database) {
                sessionTimeouts.applyInCurrentTransaction()
                block()
            }
        }

    private fun findRecord(scope: IdempotencyScope): IdempotencyRecord? =
        IdempotencyKeysTable
            .select(IDEMPOTENCY_RECORD_COLUMNS)
            .where { matchesScope(scope) }
            .singleOrNull()
            ?.let { row ->
                IdempotencyRecord(
                    scope =
                        IdempotencyScope(
                            principalScope = row[IdempotencyKeysTable.principalScope],
                            httpMethod = row[IdempotencyKeysTable.httpMethod],
                            routeTemplate = row[IdempotencyKeysTable.routeTemplate],
                            key = row[IdempotencyKeysTable.idempotencyKey],
                        ),
                    requestHash = row[IdempotencyKeysTable.requestHash],
                    status = row[IdempotencyKeysTable.status],
                    statusCode = row[IdempotencyKeysTable.statusCode],
                    responseBody = row[IdempotencyKeysTable.responseBody],
                    responseHeaders = decodeResponseHeaders(row[IdempotencyKeysTable.responseHeaders]),
                    createdAt = row[IdempotencyKeysTable.createdAt],
                    expiresAt = row[IdempotencyKeysTable.expiresAt],
                )
            }

    private fun existingOutcome(
        scope: IdempotencyScope,
        fingerprint: String,
        existing: IdempotencyRecord?,
        now: Instant,
    ): IdempotencyExecution? {
        val result = existing?.toExecutionIfCurrent(fingerprint, now)
        if (existing != null && result == null) deleteRecord(scope)
        return result
    }

    private fun deleteRecord(scope: IdempotencyScope) {
        IdempotencyKeysTable.deleteWhere { matchesScope(scope) }
    }

    private fun tryInsertLock(
        scope: IdempotencyScope,
        fingerprint: String,
        createdAt: Instant,
        claimToken: String = "",
    ): Boolean =
        IdempotencyKeysTable
            .insertIgnore {
                it[principalScope] = scope.principalScope
                it[httpMethod] = scope.httpMethod
                it[routeTemplate] = scope.routeTemplate
                it[idempotencyKey] = scope.key
                it[requestHash] = fingerprint
                it[status] = IdempotencyStatus.PENDING
                it[statusCode] = 0
                it[responseBody] = claimToken
                it[responseHeaders] = EMPTY_HEADERS_JSON
                it[IdempotencyKeysTable.createdAt] = createdAt
                it[expiresAt] = createdAt.plusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS)
            }.insertedCount > 0

    @Suppress("CommandInjection")
    private fun tryAcquireExecutionLock(scope: IdempotencyScope): Boolean {
        val lockId = advisoryLockIdFor(scope)
        val wasAcquired =
            TransactionManager
                .current()
                .exec(
                    stmt = "SELECT pg_try_advisory_xact_lock(?)",
                    args = listOf(LongColumnType() to lockId),
                    explicitStatementType = StatementType.SELECT,
                ) { resultSet ->
                    resultSet.next() && resultSet.getBoolean(1)
                }
        return wasAcquired == true
    }

    @Suppress("CommandInjection")
    private fun acquireExecutionLock(scope: IdempotencyScope): Boolean {
        val lockId = advisoryLockIdFor(scope)
        TransactionManager.current().exec(
            stmt = LOCK_TIMEOUT_SQL,
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            resultSet.next()
        }
        val isAcquired =
            try {
                TransactionManager
                    .current()
                    .exec(
                        stmt = "SELECT pg_advisory_xact_lock(?)",
                        args = listOf(LongColumnType() to lockId),
                        explicitStatementType = StatementType.SELECT,
                    ) { resultSet ->
                        resultSet.next()
                    } == true
            } catch (failure: SQLException) {
                if (failure.sqlState == SQL_STATE_LOCK_NOT_AVAILABLE || failure.sqlState == SQL_STATE_QUERY_CANCELED) {
                    false
                } else {
                    throw failure
                }
            }
        if (isAcquired) {
            sessionTimeouts.applyInCurrentTransaction()
        }
        return isAcquired
    }

    private fun advisoryLockIdFor(scope: IdempotencyScope): Long {
        val scopedTuple =
            "${scope.principalScope}\u0000${scope.httpMethod}\u0000${scope.routeTemplate}\u0000${scope.key}"
        return MessageDigest
            .getInstance("SHA-256")
            .digest("$IDEMPOTENCY_LOCK_DOMAIN$scopedTuple".toByteArray(StandardCharsets.UTF_8))
            .let(ByteBuffer::wrap)
            .long
    }
}

internal fun IdempotencyRecord.toExecutionIfCurrent(
    fingerprint: String,
    now: Instant,
): IdempotencyExecution? {
    if (isExpired(now)) return null
    if (isFingerprintMismatch(fingerprint)) {
        return IdempotencyExecution.Rejected(
            statusCode = HttpStatusCode.UnprocessableEntity.value,
            error = IDEMPOTENCY_KEY_PAYLOAD_MISMATCH,
        )
    }

    return when (status) {
        IdempotencyStatus.COMPLETED -> {
            IdempotencyExecution.Completed(
                result =
                    IdempotentResult(
                        statusCode = HttpStatusCode.fromValue(statusCode),
                        body = responseBody,
                        responseHeaders = responseHeaders,
                    ),
                wasReplayed = true,
            )
        }

        IdempotencyStatus.PENDING -> {
            IdempotencyExecution.Rejected(
                statusCode = HttpStatusCode.Conflict.value,
                error = REQUEST_IN_PROGRESS,
                retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
            )
        }
    }
}

private fun IdempotencyRecord.isExpired(now: Instant): Boolean =
    when (status) {
        IdempotencyStatus.COMPLETED -> {
            !expiresAt.isAfter(now) ||
                createdAt.isBefore(now.minus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration()))
        }

        IdempotencyStatus.PENDING -> {
            !expiresAt.isAfter(now) ||
                createdAt.isBefore(now.minusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS))
        }
    }

private fun IdempotencyRecord.isFingerprintMismatch(fingerprint: String): Boolean =
    when {
        status == IdempotencyStatus.COMPLETED && requestHash.isEmpty() -> {
            true
        }

        requestHash.isEmpty() -> {
            false
        }

        else -> {
            !MessageDigest.isEqual(
                requestHash.toByteArray(StandardCharsets.UTF_8),
                fingerprint.toByteArray(StandardCharsets.UTF_8),
            )
        }
    }

internal fun keyedFingerprintHash(
    secret: String,
    fingerprint: String,
): String = keyedHash(secret, FINGERPRINT_HASH_DOMAIN, fingerprint)

internal fun keyedHash(
    secret: String,
    domain: String,
    value: String,
): String {
    require(value.isNotBlank()) { "Idempotency keyed-hash input must not be blank" }
    require(secret.isNotBlank()) { "Idempotency fingerprint secret must not be blank" }

    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
    val message = "$domain$value".toByteArray(StandardCharsets.UTF_8)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(message))
}

private fun inProgressRejection(): IdempotencyExecution.Rejected =
    IdempotencyExecution.Rejected(
        statusCode = HttpStatusCode.Conflict.value,
        error = REQUEST_IN_PROGRESS,
        retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
    )

private fun matchesPendingClaim(
    scope: IdempotencyScope,
    claimToken: String,
): Op<Boolean> =
    matchesScope(scope) and
        (IdempotencyKeysTable.status eq IdempotencyStatus.PENDING) and
        (IdempotencyKeysTable.responseBody eq claimToken)

private fun matchesScope(scope: IdempotencyScope): Op<Boolean> =
    (IdempotencyKeysTable.principalScope eq scope.principalScope) and
        (IdempotencyKeysTable.httpMethod eq scope.httpMethod) and
        (IdempotencyKeysTable.routeTemplate eq scope.routeTemplate) and
        (IdempotencyKeysTable.idempotencyKey eq scope.key)

private fun decodeResponseHeaders(raw: String): Map<String, String> =
    if (raw.isBlank() || raw == EMPTY_HEADERS_JSON) {
        emptyMap()
    } else {
        Json.decodeFromString<Map<String, String>>(raw)
    }
