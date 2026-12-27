/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import kotlin.time.toJavaDuration

class FakeIdempotencyStore(
    private val hmacKey: String = PROCESS_HMAC_KEY,
) : IdempotencyStore {
    private val mutex = Mutex()
    private val records = mutableMapOf<IdempotencyScope, IdempotencyRecord>()

    override fun hashFingerprint(requestFingerprint: String): String = keyedFingerprintHash(hmacKey, requestFingerprint)

    override fun hashAnonPrincipal(canonicalSourceIpKey: String): String =
        keyedHash(hmacKey, "idempotency-anon-principal-v1:", canonicalSourceIpKey)

    override suspend fun find(scope: IdempotencyScope): IdempotencyRecord? = mutex.withLock { records[scope] }

    override suspend fun purgeExpiredRecords(): Int = purgeExpiredRecords(emptySet())

    override suspend fun purgeExpiredRecords(excludePrincipalScopes: Set<String>): Int =
        mutex.withLock {
            val now = Instant.now()
            val expiredScopes =
                records.values
                    .filter { record ->
                        !record.expiresAt.isAfter(now) &&
                            record.scope.principalScope !in excludePrincipalScopes
                    }.map(IdempotencyRecord::scope)

            expiredScopes.forEach(records::remove)
            expiredScopes.size
        }

    override suspend fun execute(
        scope: IdempotencyScope,
        fingerprint: String,
        handler: suspend () -> IdempotentResult,
    ): IdempotencyExecution {
        val claimToken =
            when (val claim = claimLock(scope, fingerprint)) {
                is ClaimResult.Existing -> return claim.execution
                is ClaimResult.Claimed -> claim.claimToken
            }
        return runClaimed(scope, claimToken, handler)
    }

    override suspend fun <T> executePrepared(
        scope: IdempotencyScope,
        fingerprint: String,
        prepare: suspend () -> T,
        handler: suspend (T) -> IdempotentResult,
    ): IdempotencyExecution {
        val claimToken =
            when (val claim = claimLock(scope, fingerprint)) {
                is ClaimResult.Existing -> return claim.execution
                is ClaimResult.Claimed -> claim.claimToken
            }

        var completed = false
        try {
            val prepared = prepare()
            val execution = runClaimed(scope, claimToken) { handler(prepared) }
            completed = true
            return execution
        } finally {
            if (!completed) {
                withContext(NonCancellable) {
                    releasePendingClaim(scope, claimToken)
                }
            }
        }
    }

    fun seed(record: IdempotencyRecord) {
        records[record.scope] = record
    }

    private sealed interface ClaimResult {
        data class Claimed(
            val claimToken: String,
        ) : ClaimResult

        data class Existing(
            val execution: IdempotencyExecution,
        ) : ClaimResult
    }

    private suspend fun claimLock(
        scope: IdempotencyScope,
        fingerprint: String,
    ): ClaimResult =
        mutex.withLock {
            val existing = records[scope]
            val existingOutcome = existing?.toExecutionIfCurrent(fingerprint, Instant.now())
            if (existingOutcome != null) return@withLock ClaimResult.Existing(existingOutcome)
            if (existing != null) records.remove(scope)

            val claimToken = UUID.randomUUID().toString()
            val now = Instant.now()
            records[scope] =
                IdempotencyRecord(
                    scope = scope,
                    requestHash = fingerprint,
                    status = IdempotencyStatus.PENDING,
                    statusCode = 0,
                    responseBody = claimToken,
                    responseHeaders = emptyMap(),
                    createdAt = now,
                    expiresAt = now.plusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS),
                )
            ClaimResult.Claimed(claimToken)
        }

    private suspend fun runClaimed(
        scope: IdempotencyScope,
        claimToken: String,
        handler: suspend () -> IdempotentResult,
    ): IdempotencyExecution {
        var completed = false
        try {
            val stillClaimed = mutex.withLock { isPendingClaim(scope, claimToken) }
            if (!stillClaimed) {
                completed = true
                return IdempotencyExecution.Rejected(
                    statusCode = HttpStatusCode.Conflict.value,
                    error = REQUEST_IN_PROGRESS,
                    retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                )
            }

            val result = handler()
            mutex.withLock {
                if (result.shouldCacheResponse) {
                    completeRecord(scope, claimToken, result)
                } else {
                    if (isPendingClaim(scope, claimToken)) records.remove(scope)
                }
            }
            completed = true
            return IdempotencyExecution.Completed(result, wasReplayed = false)
        } finally {
            if (!completed) {
                withContext(NonCancellable) {
                    releasePendingClaim(scope, claimToken)
                }
            }
        }
    }

    private suspend fun releasePendingClaim(
        scope: IdempotencyScope,
        claimToken: String,
    ) {
        mutex.withLock {
            if (isPendingClaim(scope, claimToken)) {
                records.remove(scope)
            }
        }
    }

    private fun isPendingClaim(
        scope: IdempotencyScope,
        claimToken: String,
    ): Boolean = records[scope]?.let { it.status == IdempotencyStatus.PENDING && it.responseBody == claimToken } == true

    private fun completeRecord(
        scope: IdempotencyScope,
        claimToken: String,
        result: IdempotentResult,
    ) {
        val existing = records[scope] ?: return
        if (existing.status != IdempotencyStatus.PENDING || existing.responseBody != claimToken) return
        records[scope] =
            existing.copy(
                status = IdempotencyStatus.COMPLETED,
                statusCode = result.statusCode.value,
                responseBody = result.body,
                responseHeaders = result.responseHeaders,
                expiresAt = Instant.now().plus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration()),
            )
    }

    private companion object {
        private val PROCESS_HMAC_KEY: String = UUID.randomUUID().toString()
    }
}
