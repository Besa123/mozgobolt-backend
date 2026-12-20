/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.data.idempotency.database.IdempotencyKeysTable
import com.mozgobolt.core.database.PostgresDatabaseClock
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

internal const val IDEMPOTENCY_LOCK_TIMEOUT_SECONDS = 300L
internal val IDEMPOTENCY_RESPONSE_RETENTION = 24.hours
private const val IDEMPOTENCY_LOCK_DOMAIN = "mozgobolt-idempotency-v1:"
internal const val REQUEST_IN_PROGRESS = "REQUEST_IN_PROGRESS"
internal const val IDEMPOTENCY_KEY_PAYLOAD_MISMATCH = "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD"
internal const val IN_PROGRESS_RETRY_AFTER_SECONDS = 1
private const val EMPTY_HEADERS_JSON = "{}"
private const val PRINCIPAL_SCOPE_MAX_LENGTH = 128
private const val HTTP_METHOD_MAX_LENGTH = 16
private const val ROUTE_TEMPLATE_MAX_LENGTH = 255
private const val IDEMPOTENCY_KEY_MAX_LENGTH = 64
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
) : IdempotencyStore {
    init {
        require(fingerprintSecret.isNotBlank()) { "Idempotency fingerprint secret must not be blank" }
    }

    override fun hashFingerprint(requestFingerprint: String): String =
        keyedFingerprintHash(fingerprintSecret, requestFingerprint)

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

    override suspend fun purgeExpiredRecords(): Int =
        withDatabaseTransaction {
            val now = PostgresDatabaseClock.now()
            // Both COMPLETED rows (expires_at = created_at + retention) and PENDING rows
            // (expires_at = created_at + IDEMPOTENCY_LOCK_TIMEOUT_SECONDS) expire via expires_at,
            // allowing PostgreSQL to satisfy the purge with idx_idempotency_keys_expires_at.
            IdempotencyKeysTable.deleteWhere { IdempotencyKeysTable.expiresAt lessEq now }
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
                deleteRecord(scope)
            }

            IdempotencyExecution.Completed(result = result, wasReplayed = false)
        }

    private suspend fun <T> withDatabaseTransaction(block: suspend () -> T): T =
        withContext(transactionDispatcher) {
            suspendTransaction(db = database) { block() }
        }

    private fun findRecord(scope: IdempotencyScope): IdempotencyRecord? =
        IdempotencyKeysTable
            .selectAll()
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

    private fun decodeResponseHeaders(raw: String): Map<String, String> =
        if (raw.isBlank() || raw == EMPTY_HEADERS_JSON) {
            emptyMap()
        } else {
            Json.decodeFromString<Map<String, String>>(raw)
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

    private fun matchesScope(scope: IdempotencyScope): Op<Boolean> =
        (IdempotencyKeysTable.principalScope eq scope.principalScope) and
            (IdempotencyKeysTable.httpMethod eq scope.httpMethod) and
            (IdempotencyKeysTable.routeTemplate eq scope.routeTemplate) and
            (IdempotencyKeysTable.idempotencyKey eq scope.key)

    private fun tryInsertLock(
        scope: IdempotencyScope,
        fingerprint: String,
        createdAt: Instant,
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
                it[responseBody] = ""
                it[responseHeaders] = EMPTY_HEADERS_JSON
                it[IdempotencyKeysTable.createdAt] = createdAt
                it[expiresAt] = createdAt.plusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS)
            }.insertedCount > 0

    @Suppress("CommandInjection")
    private fun tryAcquireExecutionLock(scope: IdempotencyScope): Boolean {
        val scopedTuple =
            "${scope.principalScope}\u0000${scope.httpMethod}\u0000${scope.routeTemplate}\u0000${scope.key}"
        val lockId =
            MessageDigest
                .getInstance("SHA-256")
                .digest("$IDEMPOTENCY_LOCK_DOMAIN$scopedTuple".toByteArray(StandardCharsets.UTF_8))
                .let(ByteBuffer::wrap)
                .long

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
): String {
    require(fingerprint.isNotBlank()) { "Idempotency request fingerprint must not be blank" }
    require(secret.isNotBlank()) { "Idempotency fingerprint secret must not be blank" }

    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
    val message = "idempotency-request-fingerprint-v1:$fingerprint".toByteArray(StandardCharsets.UTF_8)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(message))
}
