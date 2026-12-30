/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

class AccessTokenSessionValidatorITest {
    @Test
    fun `access token validity and remaining lifetime use database time and active family`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("user@example.com", "Str0ngPassphrase1")
            val familyId = "active-family"
            val accessTokenExpiresAt = Instant.parse("2030-01-02T03:04:05Z")
            val refreshTokenExpiresAt = accessTokenExpiresAt.plusSeconds(3600)
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = "stored-refresh-token",
                familyId = familyId,
                tokenExpiresAt = refreshTokenExpiresAt,
                familyExpiresAt = refreshTokenExpiresAt,
            )
            harness.repository.databaseNow = accessTokenExpiresAt.minusNanos(1)
            val validator =
                AccessTokenSessionValidatorI(harness.repository, NoopTransactionalRunner(), SessionRevocationBus())

            assertEquals(
                1.nanoseconds,
                validator.remainingValidity(user.id, familyId, accessTokenExpiresAt),
            )
            assertTrue(validator.isActive(user.id, familyId, accessTokenExpiresAt))

            harness.repository.databaseNow = accessTokenExpiresAt
            assertNull(validator.remainingValidity(user.id, familyId, accessTokenExpiresAt))
            assertFalse(validator.isActive(user.id, familyId, accessTokenExpiresAt))

            harness.repository.databaseNow = accessTokenExpiresAt.minusSeconds(1)
            harness.repository.revokeTokenFamily(familyId)
            assertNull(validator.remainingValidity(user.id, familyId, accessTokenExpiresAt))
        }
    }

    @Test
    fun `remaining access-token lifetime is capped by the active refresh-family expiry`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("user@example.com", "Str0ngPassphrase1")
            val familyId = "short-family"
            val familyExpiresAt = Instant.parse("2030-01-02T03:04:05Z")
            val accessTokenExpiresAt = familyExpiresAt.plusSeconds(600)
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = "short-family-refresh-token",
                familyId = familyId,
                tokenExpiresAt = familyExpiresAt,
                familyExpiresAt = familyExpiresAt,
            )
            harness.repository.databaseNow = familyExpiresAt.minusNanos(1)
            val validator =
                AccessTokenSessionValidatorI(harness.repository, NoopTransactionalRunner(), SessionRevocationBus())

            assertEquals(
                1.nanoseconds,
                validator.remainingValidity(user.id, familyId, accessTokenExpiresAt),
            )

            harness.repository.databaseNow = familyExpiresAt
            assertNull(validator.remainingValidity(user.id, familyId, accessTokenExpiresAt))
        }
    }
}
