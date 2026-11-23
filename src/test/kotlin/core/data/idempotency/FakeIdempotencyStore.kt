/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import io.ktor.http.HttpStatusCode
import java.time.Instant
import kotlin.time.toJavaDuration

class FakeIdempotencyStore : IdempotencyStore {
    private val records = mutableMapOf<IdempotencyScope, IdempotencyRecord>()

    override fun hashFingerprint(requestFingerprint: String): String =
        keyedFingerprintHash("test-idempotency-fingerprint-secret", requestFingerprint)

    override suspend fun find(scope: IdempotencyScope): IdempotencyRecord? = records[scope]

    override suspend fun purgeExpiredRecords(): Int {
        val now = Instant.now()
        val expiredScopes =
            records.values
                .filter { record -> !record.expiresAt.isAfter(now) }
                .map(IdempotencyRecord::scope)

        expiredScopes.forEach(records::remove)
        return expiredScopes.size
    }

    override suspend fun execute(
        scope: IdempotencyScope,
        fingerprint: String,
        handler: suspend () -> IdempotentResult,
    ): IdempotencyExecution {
        val existing = records[scope]
        val existingOutcome = existingOutcome(existing, fingerprint)
        if (existingOutcome != null) return existingOutcome
        if (existing != null) records.remove(scope)

        return if (acquireFakeLock(scope, fingerprint)) {
            runNewHandler(scope, handler)
        } else {
            IdempotencyExecution.Rejected(
                statusCode = HttpStatusCode.Conflict.value,
                error = REQUEST_IN_PROGRESS,
                retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
            )
        }
    }

    fun seed(record: IdempotencyRecord) {
        records[record.scope] = record
    }

    private fun existingOutcome(
        record: IdempotencyRecord?,
        fingerprint: String,
    ): IdempotencyExecution? = record?.toExecutionIfCurrent(fingerprint, Instant.now())

    private suspend fun runNewHandler(
        scope: IdempotencyScope,
        handler: suspend () -> IdempotentResult,
    ): IdempotencyExecution.Completed {
        var completed = false
        try {
            val result = handler()
            if (result.shouldCacheResponse) {
                completeRecord(scope, result)
            } else {
                records.remove(scope)
            }
            completed = true
            return IdempotencyExecution.Completed(result, wasReplayed = false)
        } finally {
            if (!completed) records.remove(scope)
        }
    }

    private fun acquireFakeLock(
        scope: IdempotencyScope,
        fingerprint: String,
    ): Boolean {
        if (records.containsKey(scope)) return false
        val now = Instant.now()
        records[scope] =
            IdempotencyRecord(
                scope = scope,
                requestHash = fingerprint,
                status = IdempotencyStatus.PENDING,
                statusCode = 0,
                responseBody = "",
                responseHeaders = emptyMap(),
                createdAt = now,
                expiresAt = now.plusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS),
            )
        return true
    }

    private fun completeRecord(
        scope: IdempotencyScope,
        result: IdempotentResult,
    ) {
        val existing = records[scope] ?: return
        records[scope] =
            existing.copy(
                status = IdempotencyStatus.COMPLETED,
                statusCode = result.statusCode.value,
                responseBody = result.body,
                responseHeaders = result.responseHeaders,
                expiresAt = Instant.now().plus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration()),
            )
    }
}
