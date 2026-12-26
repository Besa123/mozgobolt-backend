/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class IdempotencyRetentionPurgerTest {
    private class RecordingStore : IdempotencyStore by FakeIdempotencyStore() {
        var attemptCount = 0
            private set
        var throwOnNextPurge: Throwable? = null
        var deletedCountToReturn = 0
        val excludedPrincipalScopesHistory = mutableListOf<Set<String>>()

        override suspend fun purgeExpiredRecords(): Int = purgeExpiredRecords(emptySet())

        override suspend fun purgeExpiredRecords(excludePrincipalScopes: Set<String>): Int {
            attemptCount++
            excludedPrincipalScopesHistory += excludePrincipalScopes
            throwOnNextPurge?.let {
                throwOnNextPurge = null
                throw it
            }
            return deletedCountToReturn
        }
    }

    private suspend fun pollUntil(
        timeoutMs: Long = 3000,
        intervalMs: Long = 15,
        condition: () -> Boolean,
    ) {
        val startedAt = TimeSource.Monotonic.markNow()
        val timeout = timeoutMs.milliseconds
        while (startedAt.elapsedNow() < timeout) {
            if (condition()) return
            delay(intervalMs)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    @Test
    fun `nonpositive and infinite check intervals are rejected`() {
        val store = RecordingStore()
        val backgroundScope = ApplicationBackgroundScope()

        assertFailsWith<IllegalArgumentException> {
            IdempotencyRetentionPurger(store, backgroundScope, checkInterval = 0.milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            IdempotencyRetentionPurger(store, backgroundScope, checkInterval = (-1).milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            IdempotencyRetentionPurger(store, backgroundScope, checkInterval = kotlin.time.Duration.INFINITE)
        }
    }

    @Test
    fun `purge delegates to the store`() =
        runBlocking {
            val store = RecordingStore().apply { deletedCountToReturn = 3 }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            assertEquals(3, purger.purge())
            assertEquals(1, store.attemptCount)
        }

    @Test
    fun `a failed purge does not stop future cleanup attempts`() =
        runBlocking {
            val store = RecordingStore().apply { throwOnNextPurge = IOException("simulated transient DB failure") }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )

            try {
                purger.start()
                pollUntil { store.attemptCount >= 1 }
                pollUntil { store.attemptCount >= 2 }
            } finally {
                purger.stop()
            }
        }

    @Test
    fun `stop halts future automatic purges`() =
        runBlocking {
            val store = RecordingStore()
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )
            purger.start()
            pollUntil { store.attemptCount >= 1 }

            purger.stop()
            val countAtStop = store.attemptCount
            delay(150)

            assertEquals(countAtStop, store.attemptCount)
        }

    @Test
    fun `user hold excludes only held user principal scopes while purging unrelated users and anonymous records`() =
        runBlocking {
            val store = FakeIdempotencyStore()
            val expiredAt = Instant.now().minusSeconds(60)
            val heldUserScope =
                IdempotencyScope(
                    principalScope = userPrincipalScope(42L),
                    httpMethod = "POST",
                    routeTemplate = "/api/v1/companies",
                    key = UUID.randomUUID().toString(),
                )
            val unheldUserScope =
                IdempotencyScope(
                    principalScope = userPrincipalScope(99L),
                    httpMethod = "POST",
                    routeTemplate = "/api/v1/companies",
                    key = UUID.randomUUID().toString(),
                )
            val anonScope =
                IdempotencyScope(
                    principalScope = "anon:${UUID.randomUUID()}",
                    httpMethod = "POST",
                    routeTemplate = "/api/v1/auth/login",
                    key = UUID.randomUUID().toString(),
                )
            listOf(heldUserScope, unheldUserScope, anonScope).forEach { scope ->
                store.seed(
                    IdempotencyRecord(
                        scope = scope,
                        requestHash = store.hashFingerprint("req-${scope.key}"),
                        status = IdempotencyStatus.COMPLETED,
                        statusCode = HttpStatusCode.Created.value,
                        responseBody = "ok",
                        createdAt = expiredAt.minusSeconds(60),
                        expiresAt = expiredAt,
                    ),
                )
            }
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = userId == 42L

                    override suspend fun findActiveHeldUserIds(): Set<Long> = setOf(42L)

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = false
                }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    legalHoldChecker = legalHoldChecker,
                )

            assertEquals(2, purger.purge())
            assertNotNull(store.find(heldUserScope))
            assertNull(store.find(unheldUserScope))
            assertNull(store.find(anonScope))
        }

    @Test
    fun `global hold defers all idempotency purges`() =
        runBlocking {
            val store = RecordingStore().apply { deletedCountToReturn = 5 }
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                    override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = true
                }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    legalHoldChecker = legalHoldChecker,
                )

            assertEquals(0, purger.purge())
            assertEquals(0, store.attemptCount)
        }

    @Test
    fun `company or vehicle hold without user or global hold does not block idempotency purge`() =
        runBlocking {
            val store = RecordingStore().apply { deletedCountToReturn = 4 }
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                    override suspend fun hasActiveHoldForCompany(companyId: Long): Boolean = companyId == 7L

                    override suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean = vehicleId == 8L

                    override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

                    override suspend fun findActiveHeldCompanyIds(): Set<Long> = setOf(7L)

                    override suspend fun findActiveHeldVehicleIds(): Set<Long> = setOf(8L)

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = false
                }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    legalHoldChecker = legalHoldChecker,
                )

            assertEquals(4, purger.purge())
            assertEquals(1, store.attemptCount)
            assertEquals(listOf(emptySet()), store.excludedPrincipalScopesHistory)
        }

    @Test
    fun `purge reads a single ActiveLegalHoldState snapshot without calling legacy split hold queries`() =
        runBlocking {
            val store = RecordingStore().apply { deletedCountToReturn = 2 }
            var stateCalls = 0
            var globalCalls = 0
            var userIdCalls = 0
            var scopeCalls = 0
            var nextState: ActiveLegalHoldState = ActiveLegalHoldState.Global
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                    override suspend fun findActiveHeldUserIds(): Set<Long> {
                        userIdCalls++
                        return emptySet()
                    }

                    override suspend fun findActiveHoldScope(): ScopedLegalHolds {
                        scopeCalls++
                        return ScopedLegalHolds()
                    }

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean {
                        globalCalls++
                        return false
                    }

                    override suspend fun findActiveHoldState(): ActiveLegalHoldState {
                        stateCalls++
                        return nextState
                    }
                }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    legalHoldChecker = legalHoldChecker,
                )

            assertEquals(0, purger.purge())
            assertEquals(1, stateCalls)
            assertEquals(0, globalCalls)
            assertEquals(0, userIdCalls)
            assertEquals(0, scopeCalls)
            assertEquals(0, store.attemptCount)

            nextState = ActiveLegalHoldState.Scoped(ScopedLegalHolds(userIds = setOf(55L)))
            assertEquals(2, purger.purge())
            assertEquals(2, stateCalls)
            assertEquals(0, globalCalls)
            assertEquals(0, userIdCalls)
            assertEquals(0, scopeCalls)
            assertEquals(listOf(setOf(userPrincipalScope(55L))), store.excludedPrincipalScopesHistory)
        }
}
