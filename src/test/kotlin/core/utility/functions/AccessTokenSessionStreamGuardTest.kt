/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.feature.user.service.SessionRevocationBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class AccessTokenSessionStreamGuardTest {
    @Test
    fun `stream terminates immediately on SessionRevocationBus notification without waiting for 30s recheck`() =
        runBlocking {
            val bus = SessionRevocationBus()
            val validator =
                object : AccessTokenSessionValidator {
                    override suspend fun remainingValidity(
                        userId: Long,
                        familyId: String,
                        expiresAt: Instant,
                    ) = 15.minutes

                    override fun revocationEventsFor(
                        userId: Long,
                        familyId: String,
                    ): Flow<Unit> = bus.eventsFor(userId, familyId)
                }

            val subscribed = CompletableDeferred<Unit>()
            val infiniteStream =
                flow {
                    subscribed.complete(Unit)
                    while (true) {
                        emit(1)
                        kotlinx.coroutines.delay(50)
                    }
                }

            val collectorJob =
                launch {
                    infiniteStream.collectWhileAccessSessionActive(
                        userId = 7,
                        familyId = "fam-1",
                        accessTokenExpiresAt = Instant.now().plusSeconds(900),
                        validator = validator,
                        recheckInterval = Duration.ofSeconds(30),
                    ) {}
                }

            withTimeout(2_000) {
                subscribed.await()
                bus.notifyFamilyRevoked(userId = 7, familyId = "fam-1")
                collectorJob.join()
            }
            assertTrue(collectorJob.isCompleted)
        }

    @Test
    fun `watcher coroutine is cancelled cleanly when stream completes normally`() =
        runBlocking {
            val bus = SessionRevocationBus()
            var isWatcherCancelled = false
            val validator =
                object : AccessTokenSessionValidator {
                    override suspend fun remainingValidity(
                        userId: Long,
                        familyId: String,
                        expiresAt: Instant,
                    ) = 15.minutes

                    override fun revocationEventsFor(
                        userId: Long,
                        familyId: String,
                    ): Flow<Unit> = bus.eventsFor(userId, familyId).onCompletion { isWatcherCancelled = true }
                }

            val received = mutableListOf<Int>()
            withTimeout(2_000) {
                flowOf(1, 2, 3).collectWhileAccessSessionActive(
                    userId = 7,
                    familyId = "fam-1",
                    accessTokenExpiresAt = Instant.now().plusSeconds(900),
                    validator = validator,
                    recheckInterval = Duration.ofSeconds(30),
                ) { received += it }
            }

            assertEquals(listOf(1, 2, 3), received)
            assertTrue(isWatcherCancelled)
        }
}
