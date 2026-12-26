/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.data.idempotency.database.IdempotencyKeysTable
import com.mozgobolt.core.database.SessionTimeouts
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.toJavaDuration

class IdempotencyStoreRealDatabaseTest {
    private fun scopeFor(
        key: String,
        principalScope: String = "user:1",
        httpMethod: String = "POST",
        routeTemplate: String = "/api/v1/test",
    ) = IdempotencyScope(
        principalScope = principalScope,
        httpMethod = httpMethod,
        routeTemplate = routeTemplate,
        key = key,
    )

    private fun databaseNow(): Instant =
        checkNotNull(
            TransactionManager
                .current()
                .exec(
                    stmt = """SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')""",
                    explicitStatementType = StatementType.SELECT,
                ) { resultSet ->
                    if (resultSet.next()) Instant.parse(resultSet.getString(1)) else null
                },
        )

    @Test
    fun `a non-cacheable transient response releases its key for retry`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val scope = scopeFor("retryable-password-check")
            val fingerprint = store.hashFingerprint("same-password-request")
            val first =
                store.execute(scope, fingerprint) {
                    IdempotentResult(
                        statusCode = HttpStatusCode.ServiceUnavailable,
                        body = """{"error":"PASSWORD_CHECK_UNAVAILABLE"}""",
                        shouldCacheResponse = false,
                    )
                }

            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                assertIs<IdempotencyExecution.Completed>(first).result.statusCode,
            )
            assertNull(store.find(scope), "a transient dependency failure must not be replay-cached")

            val retry =
                store.execute(scope, fingerprint) {
                    IdempotentResult(HttpStatusCode.Created, "created")
                }
            val completed = assertIs<IdempotencyExecution.Completed>(retry)

            assertFalse(completed.wasReplayed)
            assertEquals(HttpStatusCode.Created, completed.result.statusCode)
            assertEquals(HttpStatusCode.Created.value, store.find(scope)?.statusCode)
        }
    }

    @Test
    fun `business writes, response headers, and idempotency response commit or roll back together`() {
        skipIfNoDocker()

        withRealDatabase { database, tx ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val companyRepository = CompanyRepositoryI()
            val scope = scopeFor("atomic-company-create", routeTemplate = "/api/v1/companies")
            val fingerprint = store.hashFingerprint("create-company-request")
            val inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH)

            assertFailsWith<IllegalStateException> {
                store.execute(scope, fingerprint) {
                    tx.transactional {
                        companyRepository.create("Rolled back company", inviteCode)
                    }
                    error("simulated handler failure before response completion")
                }
            }

            assertNull(tx.transactional { companyRepository.findByInviteCode(inviteCode) })
            assertNull(store.find(scope))

            val handlerCalls = AtomicInteger()
            val completed =
                store.execute(scope, fingerprint) {
                    handlerCalls.incrementAndGet()
                    val company =
                        tx.transactional {
                            companyRepository.create("Committed company", inviteCode)
                        }
                    idempotentResult(
                        statusCode = HttpStatusCode.Created,
                        body = mapOf("companyId" to company.id),
                        responseHeaders = mapOf(HttpHeaders.Location to "/api/v1/companies/${company.id}"),
                    )
                }
            val execution = assertIs<IdempotencyExecution.Completed>(completed)
            val createdCompanyId = tx.transactional { companyRepository.findByInviteCode(inviteCode)!!.id }
            assertFalse(execution.wasReplayed)
            assertEquals(HttpStatusCode.Created, execution.result.statusCode)
            assertEquals(
                mapOf(HttpHeaders.Location to "/api/v1/companies/$createdCompanyId"),
                execution.result.responseHeaders,
            )

            val replay =
                store.execute(scope, fingerprint) {
                    handlerCalls.incrementAndGet()
                    error("a completed key must replay without executing the handler")
                }
            val replayedExecution = assertIs<IdempotencyExecution.Completed>(replay)
            assertTrue(replayedExecution.wasReplayed)
            assertEquals(execution.result.body, replayedExecution.result.body)
            assertEquals(execution.result.responseHeaders, replayedExecution.result.responseHeaders)
            assertEquals(1, handlerCalls.get())
            assertTrue(tx.transactional { companyRepository.findByInviteCode(inviteCode) != null })
        }
    }

    @Test
    fun `same idempotency key is isolated across principals and routes under concurrency`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val sharedKey = UUID.randomUUID().toString()
            val user1Scope = scopeFor(sharedKey, principalScope = "user:1", routeTemplate = "/api/v1/companies")
            val user2Scope = scopeFor(sharedKey, principalScope = "user:2", routeTemplate = "/api/v1/companies")
            val otherRouteScope =
                scopeFor(sharedKey, principalScope = "user:1", routeTemplate = "/api/v1/saved-locations")
            val fingerprint = store.hashFingerprint("same-payload")

            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstToFinish = CompletableDeferred<Unit>()

            coroutineScope {
                val first =
                    async(Dispatchers.IO) {
                        store.execute(user1Scope, fingerprint) {
                            firstStarted.complete(Unit)
                            withTimeout(5_000) { allowFirstToFinish.await() }
                            IdempotentResult(HttpStatusCode.Created, "user-1-company")
                        }
                    }
                withTimeout(5_000) { firstStarted.await() }

                val secondUserResult =
                    store.execute(user2Scope, fingerprint) {
                        IdempotentResult(HttpStatusCode.Created, "user-2-company")
                    }
                val otherRouteResult =
                    store.execute(otherRouteScope, fingerprint) {
                        IdempotentResult(HttpStatusCode.Created, "user-1-location")
                    }

                assertFalse(assertIs<IdempotencyExecution.Completed>(secondUserResult).wasReplayed)
                assertFalse(assertIs<IdempotencyExecution.Completed>(otherRouteResult).wasReplayed)

                allowFirstToFinish.complete(Unit)
                val firstResult = assertIs<IdempotencyExecution.Completed>(first.await())
                assertFalse(firstResult.wasReplayed)
                assertEquals("user-1-company", firstResult.result.body)
                assertEquals("user-2-company", store.find(user2Scope)?.responseBody)
                assertEquals("user-1-location", store.find(otherRouteScope)?.responseBody)
            }
        }
    }

    @Test
    fun `a concurrent duplicate key cannot run a second handler before the first transaction commits`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val scope = scopeFor("concurrent-idempotency-key")
            val fingerprint = store.hashFingerprint("same-request")
            val handlerStarted = CompletableDeferred<Unit>()
            val allowFirstToComplete = CompletableDeferred<Unit>()
            val handlerCalls = AtomicInteger()

            coroutineScope {
                val first =
                    async(Dispatchers.IO) {
                        store.execute(scope, fingerprint) {
                            handlerCalls.incrementAndGet()
                            handlerStarted.complete(Unit)
                            withTimeout(5_000) { allowFirstToComplete.await() }
                            IdempotentResult(HttpStatusCode.Accepted, "")
                        }
                    }
                withTimeout(5_000) { handlerStarted.await() }

                val second =
                    store.execute(scope, fingerprint) {
                        handlerCalls.incrementAndGet()
                        IdempotentResult(HttpStatusCode.Accepted, "")
                    }

                assertEquals(
                    IdempotencyExecution.Rejected(
                        statusCode = HttpStatusCode.Conflict.value,
                        error = REQUEST_IN_PROGRESS,
                        retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                    ),
                    second,
                )
                allowFirstToComplete.complete(Unit)
                assertIs<IdempotencyExecution.Completed>(first.await())
                assertEquals(1, handlerCalls.get())
            }
        }
    }

    @Test
    fun `a persisted active lock is rejected and a stale lock is reclaimed`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val activeScope = scopeFor("active-idempotency-lock")
            val activeFingerprint = store.hashFingerprint("active-request")
            val staleScope = scopeFor("stale-idempotency-lock")
            val staleFingerprint = store.hashFingerprint("stale-request")

            val now = suspendTransaction(db = database) { databaseNow() }
            suspendTransaction(db = database) {
                IdempotencyKeysTable.insert {
                    it[principalScope] = activeScope.principalScope
                    it[httpMethod] = activeScope.httpMethod
                    it[routeTemplate] = activeScope.routeTemplate
                    it[idempotencyKey] = activeScope.key
                    it[requestHash] = activeFingerprint
                    it[status] = IdempotencyStatus.PENDING
                    it[statusCode] = 0
                    it[responseBody] = ""
                    it[responseHeaders] = "{}"
                    it[createdAt] = now
                    it[expiresAt] = now.plusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS)
                }
                IdempotencyKeysTable.insert {
                    it[principalScope] = staleScope.principalScope
                    it[httpMethod] = staleScope.httpMethod
                    it[routeTemplate] = staleScope.routeTemplate
                    it[idempotencyKey] = staleScope.key
                    it[requestHash] = staleFingerprint
                    it[status] = IdempotencyStatus.PENDING
                    it[statusCode] = 0
                    it[responseBody] = ""
                    it[responseHeaders] = "{}"
                    it[createdAt] = now.minusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS + 1)
                    it[expiresAt] = now.minusSeconds(1)
                }
            }

            assertEquals(
                IdempotencyExecution.Rejected(
                    statusCode = HttpStatusCode.Conflict.value,
                    error = REQUEST_IN_PROGRESS,
                    retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                ),
                store.execute(activeScope, activeFingerprint) {
                    error("an active persisted lock must not run a second handler")
                },
            )

            val staleExecution =
                store.execute(staleScope, staleFingerprint) {
                    IdempotentResult(HttpStatusCode.Created, "recovered")
                }
            val completed = assertIs<IdempotencyExecution.Completed>(staleExecution)
            assertFalse(completed.wasReplayed)
            assertEquals("recovered", completed.result.body)
            assertEquals(IdempotencyStatus.COMPLETED, store.find(staleScope)?.status)
            assertEquals(HttpStatusCode.Created.value, store.find(staleScope)?.statusCode)
        }
    }

    @Test
    fun `an expired completed key can be reused with a new payload`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val scope = scopeFor("expired-idempotency-key")
            val originalFingerprint = store.hashFingerprint("original-request")

            store.execute(scope, originalFingerprint) {
                IdempotentResult(HttpStatusCode.Created, "original response")
            }

            val createdAt = checkNotNull(store.find(scope)).createdAt
            suspendTransaction(db = database) {
                IdempotencyKeysTable.update({
                    (IdempotencyKeysTable.principalScope eq scope.principalScope) and
                        (IdempotencyKeysTable.httpMethod eq scope.httpMethod) and
                        (IdempotencyKeysTable.routeTemplate eq scope.routeTemplate) and
                        (IdempotencyKeysTable.idempotencyKey eq scope.key)
                }) {
                    it[IdempotencyKeysTable.createdAt] =
                        createdAt.minus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration()).minusSeconds(1)
                    it[IdempotencyKeysTable.expiresAt] = createdAt.minusSeconds(1)
                }
            }

            val newFingerprint = store.hashFingerprint("request after retention")
            val handlerCalls = AtomicInteger()
            val execution =
                store.execute(scope, newFingerprint) {
                    handlerCalls.incrementAndGet()
                    IdempotentResult(HttpStatusCode.OK, "fresh response")
                }

            val completed = assertIs<IdempotencyExecution.Completed>(execution)
            assertFalse(completed.wasReplayed)
            assertEquals(HttpStatusCode.OK, completed.result.statusCode)
            assertEquals("fresh response", completed.result.body)
            assertEquals(1, handlerCalls.get())
            assertEquals(newFingerprint, store.find(scope)?.requestHash)
        }
    }

    @Test
    fun `purging removes only expired responses and stale pending locks`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, "integration-test-idempotency-fingerprint-secret")
            val now = suspendTransaction(db = database) { databaseNow() }
            val responseCutoff = now.minus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration())
            val staleLockCutoff = now.minusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS)
            val expiredCompletedScope = scopeFor("expired-completed-key")
            val retainedCompletedScope = scopeFor("retained-completed-key")
            val stalePendingScope = scopeFor("stale-pending-key")
            val activePendingScope = scopeFor("active-pending-key")

            suspendTransaction(db = database) {
                listOf(
                    IdempotencyRecord(
                        scope = expiredCompletedScope,
                        requestHash = store.hashFingerprint("expired"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "expired response",
                        createdAt = responseCutoff.minusSeconds(60),
                        expiresAt = now.minusSeconds(60),
                    ),
                    IdempotencyRecord(
                        scope = retainedCompletedScope,
                        requestHash = store.hashFingerprint("retained"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "retained response",
                        createdAt = responseCutoff.plusSeconds(60),
                        expiresAt = now.plusSeconds(60),
                    ),
                    IdempotencyRecord(
                        scope = stalePendingScope,
                        requestHash = store.hashFingerprint("stale"),
                        status = IdempotencyStatus.PENDING,
                        statusCode = 0,
                        responseBody = "",
                        createdAt = staleLockCutoff.minusSeconds(60),
                        expiresAt = now.minusSeconds(60),
                    ),
                    IdempotencyRecord(
                        scope = activePendingScope,
                        requestHash = store.hashFingerprint("active"),
                        status = IdempotencyStatus.PENDING,
                        statusCode = 0,
                        responseBody = "",
                        createdAt = staleLockCutoff.plusSeconds(60),
                        expiresAt = now.plusSeconds(60),
                    ),
                ).forEach { record ->
                    IdempotencyKeysTable.insert {
                        it[principalScope] = record.scope.principalScope
                        it[httpMethod] = record.scope.httpMethod
                        it[routeTemplate] = record.scope.routeTemplate
                        it[idempotencyKey] = record.scope.key
                        it[requestHash] = record.requestHash
                        it[status] = record.status
                        it[statusCode] = record.statusCode
                        it[responseBody] = record.responseBody
                        it[responseHeaders] = "{}"
                        it[createdAt] = record.createdAt
                        it[expiresAt] = record.expiresAt
                    }
                }
            }

            assertEquals(2, store.purgeExpiredRecords())
            assertNull(store.find(expiredCompletedScope))
            assertNull(store.find(stalePendingScope))
            assertEquals(HttpStatusCode.Created.value, store.find(retainedCompletedScope)?.statusCode)
            assertEquals(IdempotencyStatus.PENDING, store.find(activePendingScope)?.status)
        }
    }

    @Test
    fun `purging with excludePrincipalScopes preserves held users expired records while purging unrelated scopes`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, UUID.randomUUID().toString())
            val now = suspendTransaction(db = database) { databaseNow() }
            val responseCutoff = now.minus(IDEMPOTENCY_RESPONSE_RETENTION.toJavaDuration())
            val heldUserScope = scopeFor("held-user-expired", principalScope = userPrincipalScope(42L))
            val unheldUserScope = scopeFor("unheld-user-expired", principalScope = userPrincipalScope(99L))
            val anonScope = scopeFor("anon-expired", principalScope = "anon:${UUID.randomUUID()}")
            val heldUserRetainedScope = scopeFor("held-user-retained", principalScope = userPrincipalScope(42L))

            suspendTransaction(db = database) {
                listOf(
                    IdempotencyRecord(
                        scope = heldUserScope,
                        requestHash = store.hashFingerprint("held-expired"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "held-expired",
                        createdAt = responseCutoff.minusSeconds(120),
                        expiresAt = now.minusSeconds(120),
                    ),
                    IdempotencyRecord(
                        scope = unheldUserScope,
                        requestHash = store.hashFingerprint("unheld-expired"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "unheld-expired",
                        createdAt = responseCutoff.minusSeconds(120),
                        expiresAt = now.minusSeconds(120),
                    ),
                    IdempotencyRecord(
                        scope = anonScope,
                        requestHash = store.hashFingerprint("anon-expired"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "anon-expired",
                        createdAt = responseCutoff.minusSeconds(120),
                        expiresAt = now.minusSeconds(120),
                    ),
                    IdempotencyRecord(
                        scope = heldUserRetainedScope,
                        requestHash = store.hashFingerprint("held-retained"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "held-retained",
                        createdAt = responseCutoff.plusSeconds(120),
                        expiresAt = now.plusSeconds(120),
                    ),
                ).forEach { record ->
                    IdempotencyKeysTable.insert {
                        it[principalScope] = record.scope.principalScope
                        it[httpMethod] = record.scope.httpMethod
                        it[routeTemplate] = record.scope.routeTemplate
                        it[idempotencyKey] = record.scope.key
                        it[requestHash] = record.requestHash
                        it[status] = record.status
                        it[statusCode] = record.statusCode
                        it[responseBody] = record.responseBody
                        it[responseHeaders] = "{}"
                        it[createdAt] = record.createdAt
                        it[expiresAt] = record.expiresAt
                    }
                }
            }

            assertEquals(2, store.purgeExpiredRecords(setOf(userPrincipalScope(42L))))
            assertEquals("held-expired", store.find(heldUserScope)?.responseBody)
            assertEquals("held-retained", store.find(heldUserRetainedScope)?.responseBody)
            assertNull(store.find(unheldUserScope))
            assertNull(store.find(anonScope))

            // Once the hold is released (no excluded scopes), the remaining expired row is purged.
            assertEquals(1, store.purgeExpiredRecords(emptySet()))
            assertNull(store.find(heldUserScope))
            assertEquals("held-retained", store.find(heldUserRetainedScope)?.responseBody)
        }
    }

    @Test
    fun `executePrepared runs prepare strictly once under concurrency and releases claim on failure or cancellation`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, UUID.randomUUID().toString())
            val scope = scopeFor("prepared-concurrent-real-db")
            val fingerprint = store.hashFingerprint("register-payload")
            val prepareCalls = AtomicInteger(0)
            val handlerCalls = AtomicInteger(0)
            val prepareStarted = CompletableDeferred<Unit>()
            val releasePrepare = CompletableDeferred<Unit>()

            coroutineScope {
                val first =
                    async(Dispatchers.IO) {
                        store.executePrepared(
                            scope = scope,
                            fingerprint = fingerprint,
                            prepare = {
                                prepareCalls.incrementAndGet()
                                prepareStarted.complete(Unit)
                                withTimeout(5_000) { releasePrepare.await() }
                                "prepared-secret"
                            },
                            handler = { prepared ->
                                handlerCalls.incrementAndGet()
                                IdempotentResult(HttpStatusCode.Created, prepared)
                            },
                        )
                    }
                withTimeout(5_000) { prepareStarted.await() }

                val concurrent =
                    store.executePrepared(
                        scope = scope,
                        fingerprint = fingerprint,
                        prepare = {
                            prepareCalls.incrementAndGet()
                            "should-not-run"
                        },
                        handler = { prepared ->
                            handlerCalls.incrementAndGet()
                            IdempotentResult(HttpStatusCode.Created, prepared)
                        },
                    )
                assertEquals(
                    IdempotencyExecution.Rejected(
                        statusCode = HttpStatusCode.Conflict.value,
                        error = REQUEST_IN_PROGRESS,
                        retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                    ),
                    concurrent,
                )

                releasePrepare.complete(Unit)
                val firstCompleted = assertIs<IdempotencyExecution.Completed>(first.await())
                assertEquals("prepared-secret", firstCompleted.result.body)
                assertEquals(1, prepareCalls.get())
                assertEquals(1, handlerCalls.get())
            }

            val failureScope = scopeFor("prepared-cancel-real-db")
            val failureFingerprint = store.hashFingerprint("cancel-payload")
            assertFailsWith<CancellationException> {
                store.executePrepared<String>(
                    scope = failureScope,
                    fingerprint = failureFingerprint,
                    prepare = { throw CancellationException("disconnected") },
                    handler = { IdempotentResult(HttpStatusCode.Created, it) },
                )
            }
            assertNull(store.find(failureScope))

            val retryExecution =
                store.executePrepared(
                    scope = failureScope,
                    fingerprint = failureFingerprint,
                    prepare = { "recovered" },
                    handler = { IdempotentResult(HttpStatusCode.Created, it) },
                )
            val recovered = assertIs<IdempotencyExecution.Completed>(retryExecution)
            assertEquals("recovered", recovered.result.body)

            val nonCacheScope = scopeFor("prepared-noncache-real-db")
            val nonCacheFingerprint = store.hashFingerprint("noncache-payload")
            val nonCacheOutcome =
                store.executePrepared(
                    scope = nonCacheScope,
                    fingerprint = nonCacheFingerprint,
                    prepare = { "transient-err" },
                    handler = { prepared ->
                        IdempotentResult(
                            statusCode = HttpStatusCode.ServiceUnavailable,
                            body = prepared,
                            shouldCacheResponse = false,
                        )
                    },
                )
            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                assertIs<IdempotencyExecution.Completed>(nonCacheOutcome).result.statusCode,
            )
            assertNull(store.find(nonCacheScope))

            val mismatchScope = scopeFor("prepared-mismatch-real-db")
            val mismatchFp1 = store.hashFingerprint("payload-1")
            val mismatchFp2 = store.hashFingerprint("payload-2")
            val inFlightStarted = CompletableDeferred<Unit>()
            val releaseInFlight = CompletableDeferred<Unit>()
            coroutineScope {
                val first =
                    async(Dispatchers.IO) {
                        store.executePrepared(
                            scope = mismatchScope,
                            fingerprint = mismatchFp1,
                            prepare = {
                                inFlightStarted.complete(Unit)
                                withTimeout(5_000) { releaseInFlight.await() }
                                "ok"
                            },
                            handler = { IdempotentResult(HttpStatusCode.Created, it) },
                        )
                    }
                withTimeout(5_000) { inFlightStarted.await() }
                val mismatch =
                    store.executePrepared(
                        scope = mismatchScope,
                        fingerprint = mismatchFp2,
                        prepare = { error("mismatch must not run prepare") },
                        handler = { IdempotentResult(HttpStatusCode.Created, it) },
                    )
                assertEquals(
                    IdempotencyExecution.Rejected(
                        statusCode = HttpStatusCode.UnprocessableEntity.value,
                        error = IDEMPOTENCY_KEY_PAYLOAD_MISMATCH,
                    ),
                    mismatch,
                )
                releaseInFlight.complete(Unit)
                assertIs<IdempotencyExecution.Completed>(first.await())
            }
        }
    }

    @Test
    fun `completeClaimedExecution waits for brief concurrent advisory lock and completes without orphaned PENDING`() {
        skipIfNoDocker()

        withRealDatabase { database, _ ->
            val store = ExposedIdempotencyStore(database, UUID.randomUUID().toString())
            val scope = scopeFor("prepared-lock-wait-real-db")
            val fingerprint = store.hashFingerprint("lock-wait-payload")
            val scopedTuple =
                "${scope.principalScope}\u0000${scope.httpMethod}\u0000${scope.routeTemplate}\u0000${scope.key}"
            val lockId =
                MessageDigest
                    .getInstance("SHA-256")
                    .digest("mozgobolt-idempotency-v1:$scopedTuple".toByteArray(StandardCharsets.UTF_8))
                    .let(ByteBuffer::wrap)
                    .long
            val lockAcquiredByCompetitor = CompletableDeferred<Unit>()

            coroutineScope {
                val result =
                    store.executePrepared(
                        scope = scope,
                        fingerprint = fingerprint,
                        prepare = {
                            async(Dispatchers.IO) {
                                suspendTransaction(db = database) {
                                    TransactionManager.current().exec(
                                        stmt = "SELECT pg_advisory_xact_lock(?)",
                                        args = listOf(LongColumnType() to lockId),
                                        explicitStatementType = StatementType.SELECT,
                                    ) { rs -> rs.next() }
                                    lockAcquiredByCompetitor.complete(Unit)
                                    delay(150)
                                }
                            }
                            withTimeout(5_000) { lockAcquiredByCompetitor.await() }
                            "prepared-after-brief-lock"
                        },
                        handler = { prepared ->
                            IdempotentResult(HttpStatusCode.Created, prepared)
                        },
                    )
                val completed = assertIs<IdempotencyExecution.Completed>(result)
                assertEquals("prepared-after-brief-lock", completed.result.body)
                assertEquals(IdempotencyStatus.COMPLETED, store.find(scope)?.status)
            }
        }
    }

    @Test
    fun `store applies SET LOCAL timeouts and rolls back handler DB writes when shouldCacheResponse is false`() {
        skipIfNoDocker()

        withRealDatabase { database, tx ->
            val configuredTimeouts =
                SessionTimeouts(
                    statementTimeoutMs = 8_765,
                    lockTimeoutMs = 1_432,
                    idleInTransactionTimeoutMs = 19_876,
                    transactionTimeoutMs = 45_432,
                )
            val store =
                ExposedIdempotencyStore(
                    database = database,
                    fingerprintSecret = UUID.randomUUID().toString(),
                    sessionTimeouts = configuredTimeouts,
                )
            val companyRepository = CompanyRepositoryI()
            val executeScope = scopeFor("noncache-rollback-execute", routeTemplate = "/api/v1/companies")
            val executeInviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH)
            var observedTimeouts: Map<String, String>? = null

            val executeOutcome =
                store.execute(executeScope, store.hashFingerprint("execute-payload")) {
                    observedTimeouts =
                        mapOf(
                            "statement_timeout" to showSetting("statement_timeout"),
                            "lock_timeout" to showSetting("lock_timeout"),
                            "idle_in_transaction_session_timeout" to
                                showSetting("idle_in_transaction_session_timeout"),
                            "transaction_timeout" to showSetting("transaction_timeout"),
                        )
                    companyRepository.create("Rolled Back Execute Co", executeInviteCode)
                    IdempotentResult(
                        statusCode = HttpStatusCode.ServiceUnavailable,
                        body = """{"error":"TRANSIENT"}""",
                        shouldCacheResponse = false,
                    )
                }

            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                assertIs<IdempotencyExecution.Completed>(executeOutcome).result.statusCode,
            )
            assertEquals(
                mapOf(
                    "statement_timeout" to "8765ms",
                    "lock_timeout" to "1432ms",
                    "idle_in_transaction_session_timeout" to "19876ms",
                    "transaction_timeout" to "45432ms",
                ),
                observedTimeouts,
            )
            assertNull(
                tx.transactional { companyRepository.findByInviteCode(executeInviteCode) },
                "shouldCacheResponse=false in execute must roll back handler DB writes",
            )
            assertNull(store.find(executeScope))

            val preparedScope = scopeFor("noncache-rollback-prepared", routeTemplate = "/api/v1/companies")
            val preparedInviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH)
            var preparedHandlerTimeouts: Map<String, String>? = null
            val preparedOutcome =
                store.executePrepared(
                    scope = preparedScope,
                    fingerprint = store.hashFingerprint("prepared-payload"),
                    prepare = { "prepared-token" },
                    handler = {
                        preparedHandlerTimeouts =
                            mapOf(
                                "statement_timeout" to showSetting("statement_timeout"),
                                "lock_timeout" to showSetting("lock_timeout"),
                                "idle_in_transaction_session_timeout" to
                                    showSetting("idle_in_transaction_session_timeout"),
                                "transaction_timeout" to showSetting("transaction_timeout"),
                            )
                        companyRepository.create("Rolled Back Prepared Co", preparedInviteCode)
                        IdempotentResult(
                            statusCode = HttpStatusCode.ServiceUnavailable,
                            body = """{"error":"TRANSIENT"}""",
                            shouldCacheResponse = false,
                        )
                    },
                )

            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                assertIs<IdempotencyExecution.Completed>(preparedOutcome).result.statusCode,
            )
            assertEquals(
                mapOf(
                    "statement_timeout" to "8765ms",
                    "lock_timeout" to "1432ms",
                    "idle_in_transaction_session_timeout" to "19876ms",
                    "transaction_timeout" to "45432ms",
                ),
                preparedHandlerTimeouts,
                "executePrepared handler must preserve sessionTimeouts.lockTimeoutMs instead of 2000ms",
            )
            assertNull(
                tx.transactional { companyRepository.findByInviteCode(preparedInviteCode) },
                "shouldCacheResponse=false in executePrepared must roll back handler DB writes",
            )
            assertNull(store.find(preparedScope), "PENDING claim must be removed after rollback")

            // Pooled connections reused afterwards must NOT retain SET LOCAL custom timeouts.
            repeat(4) {
                val cleanTimeouts =
                    suspendTransaction(db = database) {
                        mapOf(
                            "statement_timeout" to showSetting("statement_timeout"),
                            "lock_timeout" to showSetting("lock_timeout"),
                            "idle_in_transaction_session_timeout" to
                                showSetting("idle_in_transaction_session_timeout"),
                            "transaction_timeout" to showSetting("transaction_timeout"),
                        )
                    }
                assertFalse(
                    cleanTimeouts["lock_timeout"] == "1432ms" ||
                        cleanTimeouts["statement_timeout"] == "8765ms",
                    "SET LOCAL timeouts must not leak onto subsequent pooled transactions: $cleanTimeouts",
                )
            }
        }
    }

    private fun showSetting(name: String): String =
        checkNotNull(
            TransactionManager
                .current()
                .exec(
                    stmt = "SHOW $name",
                    explicitStatementType = StatementType.SHOW,
                ) { rs ->
                    if (rs.next()) rs.getString(1) else null
                },
        )
}
