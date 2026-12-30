/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.PasswordBreachCheckError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private suspend fun Harness.requestPasswordResetToken(email: String): String {
    service.requestPasswordReset(email)
    return emailOutbox.passwordResetEmails.last().rawToken
}

class UserServicePasswordResetTest {
    // --- requestPasswordReset ---------------------------------------------------------------

    @Test
    fun `requesting a reset for an unknown email returns success without queueing an email`() {
        runBlocking {
            val harness = newHarness()

            harness.service.requestPasswordReset("nobody@example.com")

            assertTrue(harness.emailOutbox.passwordResetEmails.isEmpty())
        }
    }

    @Test
    fun `requestPasswordReset executes token hashing parity on unknown email without persistence`() {
        runBlocking {
            val harness = newHarness()
            val knownInput = UUID.randomUUID().toString()
            harness.repository.seedVerifiedUser(email = "known@example.com", password = knownInput)

            harness.service.requestPasswordReset("nobody@example.com")
            val callsForUnknown = harness.tokenManager.hashTokenForStorageCallCount
            harness.service.requestPasswordReset("known@example.com")
            val callsForKnown = harness.tokenManager.hashTokenForStorageCallCount - callsForUnknown

            assertEquals(1, callsForUnknown)
            assertEquals(callsForKnown, callsForUnknown)
            assertEquals(1, harness.emailOutbox.passwordResetEmails.size)
        }
    }

    @Test
    fun `requesting a reset for a locked account still queues an email so lockout cannot DoS recovery`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            harness.repository.recordFailedLogin(user.id, lockUntil = Instant.now().plusSeconds(3600))

            harness.service.requestPasswordReset("user@example.com")

            assertEquals(1, harness.emailOutbox.passwordResetEmails.size)
        }
    }

    @Test
    fun `reset request succeeds even when lockout is active by database time`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val applicationNow = Instant.now()
            harness.repository.databaseNow = applicationNow.minusSeconds(10)
            harness.repository.recordFailedLogin(user.id, lockUntil = applicationNow.minusSeconds(5))

            harness.service.requestPasswordReset(user.email)

            assertEquals(1, harness.emailOutbox.passwordResetEmails.size)
        }
    }

    @Test
    fun `a known reset request queues its encrypted delivery intent`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")

            harness.service.requestPasswordReset("user@example.com")

            val queued = harness.emailOutbox.passwordResetEmails.single()
            assertEquals(user.id, queued.userId)
            assertEquals(queued.tokenHash, harness.tokenManager.hashTokenForStorage(queued.rawToken))
            assertTrue(harness.repository.hasPasswordResetToken(user.id))
            val audit =
                harness.auditEntries.single { it.eventType == SecurityAuditEventType.PASSWORD_RESET_REQUESTED }
            assertEquals(SecurityAuditOutcome.SUCCEEDED, audit.outcome)
            assertEquals(user.id, audit.actorUserId)
        }
    }

    @Test
    fun `reset token expiry is based on database time`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val databaseNow = Instant.parse("2026-03-01T00:00:00Z")
            harness.repository.databaseNow = databaseNow

            harness.service.requestPasswordReset("user@example.com")

            val queued = harness.emailOutbox.passwordResetEmails.single()
            val expectedExpiry =
                databaseNow.plus(
                    Duration.ofMinutes(harness.appConfig.email.resetTokenExpirationMinutes),
                )
            assertEquals(expectedExpiry, queued.expiresAt)
            assertEquals(user.id, queued.userId)
        }
    }

    @Test
    fun `requesting a reset for a known, unlocked account queues a working token`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")

            val token = harness.requestPasswordResetToken("user@example.com")

            val queued = harness.emailOutbox.passwordResetEmails.single()
            assertEquals(user.id, queued.userId)
            assertEquals(token, queued.rawToken)
            harness.service
                .validatePasswordResetToken(token)
                .fold(onSuccess = {}, onError = { fail("token from the request should validate but got $it") })
        }
    }

    @Test
    fun `requesting a reset twice after the cooldown invalidates the first token`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val t0 = java.time.Instant.parse("2026-01-01T12:00:00Z")
            harness.repository.databaseNow = t0

            val firstToken = harness.requestPasswordResetToken("user@example.com")
            harness.repository.databaseNow = t0.plusSeconds(PASSWORD_RESET_REQUEST_COOLDOWN_SECONDS)
            val secondToken = harness.requestPasswordResetToken("user@example.com")

            assertNotEquals(firstToken, secondToken)
            assertError(PasswordResetError.INVALID_TOKEN, harness.service.validatePasswordResetToken(firstToken))
            harness.service
                .validatePasswordResetToken(secondToken)
                .fold(onSuccess = {}, onError = { fail("newest token should still be valid but got $it") })
        }
    }

    @Test
    fun `requesting a reset again within the cooldown suppresses duplicate issuance`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val t0 = java.time.Instant.parse("2026-01-01T12:00:00Z")
            harness.repository.databaseNow = t0

            val firstToken = harness.requestPasswordResetToken("user@example.com")
            harness.repository.databaseNow = t0.plusSeconds(PASSWORD_RESET_REQUEST_COOLDOWN_SECONDS - 1)
            harness.service.requestPasswordReset("user@example.com")

            assertEquals(1, harness.emailOutbox.passwordResetEmails.size)
            harness.service
                .validatePasswordResetToken(firstToken)
                .fold(onSuccess = {}, onError = { fail("original token should remain valid during cooldown: $it") })
        }
    }

    // --- validatePasswordResetToken ----------------------------------------------------------

    @Test
    fun `validating a token issued by a reset request succeeds and returns the account email`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val token = harness.requestPasswordResetToken("user@example.com")

            val result = harness.service.validatePasswordResetToken(token)

            assertEquals(
                "user@example.com",
                result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") }),
            )
        }
    }

    @Test
    fun `validating an unknown token is rejected`() {
        runBlocking {
            val harness = newHarness()

            val result = harness.service.validatePasswordResetToken("unknown-token")

            assertError(PasswordResetError.INVALID_TOKEN, result)
        }
    }

    @Test
    fun `validating an expired token is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("expired-token"),
                Instant.now().minusSeconds(60),
            )

            val result = harness.service.validatePasswordResetToken("expired-token")

            assertError(PasswordResetError.EXPIRED_TOKEN, result)
        }
    }

    @Test
    fun `validation uses database time when the application clock is behind`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val expiresAt = Instant.now().plusSeconds(60)
            harness.repository.databaseNow = expiresAt.plusMillis(1)
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("database-expired-token"),
                expiresAt,
            )

            val result = harness.service.validatePasswordResetToken("database-expired-token")

            assertError(PasswordResetError.EXPIRED_TOKEN, result)
        }
    }

    @Test
    fun `validation accepts a token according to database time when the application clock is ahead`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val applicationNow = Instant.now()
            val expiresAt = applicationNow.minusSeconds(5)
            harness.repository.databaseNow = applicationNow.minusSeconds(10)
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("database-valid-token"),
                expiresAt,
            )

            val result = harness.service.validatePasswordResetToken("database-valid-token")

            assertEquals(
                user.email,
                result.fold(onSuccess = { it }, onError = { fail("database-valid token was rejected: $it") }),
            )
        }
    }

    @Test
    fun `validating a token that expired one second ago is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("just-expired"),
                Instant.now().minusSeconds(1),
            )

            val result = harness.service.validatePasswordResetToken("just-expired")

            assertError(PasswordResetError.EXPIRED_TOKEN, result)
        }
    }

    @Test
    fun `validating an already-used token is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPassphrase1")
            val hashedUsedToken = harness.tokenManager.hashTokenForStorage("used-token")
            harness.repository.createPasswordResetToken(user.id, hashedUsedToken, Instant.now().plusSeconds(3600))
            harness.repository.markPasswordResetTokenUsed(
                harness.repository.findPasswordResetToken(hashedUsedToken)!!.id,
                Instant.now(),
            )

            val result = harness.service.validatePasswordResetToken("used-token")

            assertError(PasswordResetError.INVALID_TOKEN, result)
        }
    }

    // --- confirmPasswordReset -----------------------------------------------------------------

    @Test
    fun `confirming with a valid token updates the password and revokes all sessions`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            val refreshExpiry = harness.repository.currentDatabaseTime().plusSeconds(3600)
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = "some-refresh-token-2",
                familyId = "family-1",
                tokenExpiresAt = refreshExpiry,
                familyExpiresAt = refreshExpiry,
            )
            val token = harness.requestPasswordResetToken("user@example.com")

            val result = harness.service.confirmPasswordReset(token, "NewPassphrase1x")

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            val updatedUser = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals("hashed:NewPassphrase1x", updatedUser.passwordHash)
            val revoked = harness.repository.validateAndRevokeRefreshToken(user.id, "some-refresh-token-2")
            assertTrue(
                revoked is TokenValidationResult.AlreadyRevoked,
                "all sessions must be revoked after a password reset, but token state was $revoked",
            )
        }
    }

    @Test
    fun `validating a token whose user no longer exists is rejected as user-not-found`() {
        runBlocking {
            val harness = newHarness()
            // No user is seeded for id 999 — a valid, unexpired, unused token can still exist for
            // an id that no longer resolves to a user (e.g. deleted between issuance and use).
            harness.repository.createPasswordResetToken(
                999,
                harness.tokenManager.hashTokenForStorage("orphaned-token"),
                Instant.now().plusSeconds(3600),
            )

            val result = harness.service.validatePasswordResetToken("orphaned-token")

            assertError(PasswordResetError.USER_NOT_FOUND, result)
        }
    }

    @Test
    fun `confirming with an unknown token is rejected`() {
        runBlocking {
            val harness = newHarness()

            val result = harness.service.confirmPasswordReset("unknown-token", "NewPassphrase1x")

            assertError(PasswordResetError.INVALID_TOKEN, result)
        }
    }

    @Test
    fun `confirming with an expired token is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("expired-token"),
                Instant.now().minusSeconds(60),
            )

            val result = harness.service.confirmPasswordReset("expired-token", "NewPassphrase1x")

            assertError(PasswordResetError.EXPIRED_TOKEN, result)
        }
    }

    @Test
    fun `confirmation revalidates expiry using database time`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            val expiresAt = Instant.now().plusSeconds(60)
            harness.repository.databaseNow = expiresAt.plusMillis(1)
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("database-expired-token"),
                expiresAt,
            )

            val result = harness.service.confirmPasswordReset("database-expired-token", "NewPassphrase1x")

            assertError(PasswordResetError.EXPIRED_TOKEN, result)
            assertEquals("hashed:OldPassphrase1x", harness.repository.findUserById(user.id)?.passwordHash)
            val storedToken =
                assertNotNull(
                    harness.repository.findPasswordResetToken(
                        harness.tokenManager.hashTokenForStorage("database-expired-token"),
                    ),
                )
            assertFalse(storedToken.used)
        }
    }

    @Test
    fun `confirming with a weak new password is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("some-token"),
                Instant.now().plusSeconds(3600),
            )

            val result = harness.service.confirmPasswordReset("some-token", "weak")

            assertError(PasswordResetError.WEAK_PASSWORD, result)
        }
    }

    @Test
    fun `confirming with a breached password leaves the reset token and account unchanged`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            val token = harness.requestPasswordResetToken("user@example.com")
            harness.passwordValidator.breachCheckResult = AppResult.Success(true)

            val result = harness.service.confirmPasswordReset(token, "NewPassphrase1x")

            assertError(PasswordResetError.WEAK_PASSWORD, result)
            assertEquals("hashed:OldPassphrase1x", harness.repository.findUserById(user.id)?.passwordHash)
            assertFalse(
                harness.repository.findPasswordResetToken(harness.tokenManager.hashTokenForStorage(token))!!.used,
            )
        }
    }

    @Test
    fun `confirming fails closed when the breached password service is unavailable`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            val token = harness.requestPasswordResetToken("user@example.com")
            harness.passwordValidator.breachCheckResult =
                AppResult.Error(PasswordBreachCheckError.UNAVAILABLE)

            val result = harness.service.confirmPasswordReset(token, "NewPassphrase1x")

            assertError(PasswordResetError.PASSWORD_CHECK_UNAVAILABLE, result)
            assertEquals("hashed:OldPassphrase1x", harness.repository.findUserById(user.id)?.passwordHash)
            assertFalse(
                harness.repository.findPasswordResetToken(harness.tokenManager.hashTokenForStorage(token))!!.used,
            )
        }
    }

    @Test
    fun `confirming with the same password as the current one is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "SamePassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("some-token"),
                Instant.now().plusSeconds(3600),
            )

            val result = harness.service.confirmPasswordReset("some-token", "SamePassphrase1x")

            assertError(PasswordResetError.SAME_AS_OLD, result)
        }
    }

    @Test
    fun `confirming for a locked account succeeds and clears lockout`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("some-token"),
                Instant.now().plusSeconds(3600),
            )
            harness.repository.recordFailedLogin(user.id, lockUntil = Instant.now().plusSeconds(3600))

            val result = harness.service.confirmPasswordReset("some-token", "NewPassphrase1x")

            assertTrue(result is AppResult.Success)
            assertEquals("hashed:NewPassphrase1x", harness.repository.findUserById(user.id)?.passwordHash)
            assertEquals(0, harness.repository.findUserById(user.id)?.failedLoginAttempts)
        }
    }

    @Test
    fun `reset confirmation succeeds even when lockout is active by database time`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            val applicationNow = Instant.now()
            val databaseNow = applicationNow.minusSeconds(10)
            val resetToken = "database-locked-token"
            val hashedToken = harness.tokenManager.hashTokenForStorage(resetToken)
            harness.repository.databaseNow = databaseNow
            harness.repository.createPasswordResetToken(
                user.id,
                hashedToken,
                applicationNow.plusSeconds(60),
            )
            harness.repository.recordFailedLogin(user.id, lockUntil = applicationNow.minusSeconds(5))

            val result = harness.service.confirmPasswordReset(resetToken, "NewPassphrase1x")

            assertTrue(result is AppResult.Success)
            assertEquals("hashed:NewPassphrase1x", harness.repository.findUserById(user.id)?.passwordHash)
            assertTrue(assertNotNull(harness.repository.findPasswordResetToken(hashedToken)).used)
        }
    }

    @Test
    fun `confirming with a token whose user no longer exists is rejected as user-not-found`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.createPasswordResetToken(
                999,
                harness.tokenManager.hashTokenForStorage("orphaned-token"),
                Instant.now().plusSeconds(3600),
            )

            val result = harness.service.confirmPasswordReset("orphaned-token", "NewPassphrase1x")

            assertError(PasswordResetError.USER_NOT_FOUND, result)
        }
    }

    @Test
    fun `confirming the same token twice fails the second time`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("some-token"),
                Instant.now().plusSeconds(3600),
            )

            harness.service
                .confirmPasswordReset("some-token", "NewPassphrase1x")
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            val secondAttempt = harness.service.confirmPasswordReset("some-token", "AnotherPassphrase1x")

            assertError(PasswordResetError.INVALID_TOKEN, secondAttempt)
            val updatedUser = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals(
                "hashed:NewPassphrase1x",
                updatedUser.passwordHash,
                "the second, rejected attempt must not overwrite the password set by the first",
            )
        }
    }

    @Test
    fun `confirming password reset ends the vendor's active vehicle assignment`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "vendor@example.com", password = "OldPassphrase1x")
            val assignment =
                com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment(
                    id = 44,
                    vehicleId = 12,
                    vendorUserId = user.id,
                    startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                )
            harness.assignmentTerminator.activeAssignment = assignment
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("reset-ends-shift"),
                Instant.now().plusSeconds(3600),
            )

            harness.service
                .confirmPasswordReset("reset-ends-shift", "NewPassphrase1x")
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(null, harness.assignmentTerminator.activeAssignment)
            assertEquals(listOf(assignment), harness.assignmentTerminator.notifiedAssignments)
        }
    }

    @Test
    fun `a failed conditional reset-token claim leaves the password unchanged`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("raced-token"),
                Instant.now().plusSeconds(3600),
            )
            harness.repository.failNextPasswordResetTokenClaim = true

            val result = harness.service.confirmPasswordReset("raced-token", "NewPassphrase2x")

            assertError(PasswordResetError.INVALID_TOKEN, result)
            assertEquals("hashed:OldPassphrase1x", assertNotNull(harness.repository.findUserById(user.id)).passwordHash)
            assertFalse(assertNotNull(harness.repository.findPasswordResetToken("hash:raced-token")).used)
        }
    }

    @Test
    fun `confirm rejects a reset token removed while waiting for the user lock`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("removed-during-confirm"),
                Instant.now().plusSeconds(3600),
            )
            harness.repository.removePasswordResetTokenOnSecondLookup = true

            assertError(
                PasswordResetError.INVALID_TOKEN,
                harness.service.confirmPasswordReset("removed-during-confirm", "NewPassphrase2x"),
            )
        }
    }

    @Test
    fun `confirm rejects a reset token that expires while waiting for the password check`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("expires-during-confirm"),
                Instant.now().plusSeconds(2),
            )
            harness.passwordService.verifyDelayMillis = 2_200

            assertError(
                PasswordResetError.EXPIRED_TOKEN,
                harness.service.confirmPasswordReset("expires-during-confirm", "NewPassphrase2x"),
            )
        }
    }

    @Test
    fun `a successful reset invalidates other outstanding reset tokens for the same user`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("token-a"),
                Instant.now().plusSeconds(3600),
            )
            harness.repository.createPasswordResetToken(
                user.id,
                harness.tokenManager.hashTokenForStorage("token-b"),
                Instant.now().plusSeconds(3600),
            )

            harness.service
                .confirmPasswordReset("token-a", "NewPassphrase1x")
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertError(
                PasswordResetError.INVALID_TOKEN,
                harness.service.validatePasswordResetToken("token-b"),
            )
        }
    }

    @Test
    fun `confirming password reset rejects passwords containing brand, email, or user name context terms`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "alice.smith@example.com",
                    password = "OldPassphrase1x",
                )
            val token = harness.requestPasswordResetToken(user.email)

            assertError(
                PasswordResetError.WEAK_PASSWORD,
                harness.service.confirmPasswordReset(token, "My-MozgoBolt-Passphrase-1"),
            )
            assertError(
                PasswordResetError.WEAK_PASSWORD,
                harness.service.confirmPasswordReset(token, "New-alice.smith-Passphrase"),
            )
            assertError(
                PasswordResetError.WEAK_PASSWORD,
                harness.service.confirmPasswordReset(token, "New-Seeded-Passphrase-123"),
            )
        }
    }

    @Test
    fun `confirming password reset marks email verified records sync change and clears device installations`() {
        runBlocking {
            val harness = newHarness()
            val oldPassword = UUID.randomUUID().toString()
            val newPassword = UUID.randomUUID().toString()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "unverified-reset@example.com",
                    password = oldPassword,
                    verified = false,
                    role = UserRole.VENDOR,
                )
            harness.deviceInstallationRepository.seed(
                user.id,
                UUID.randomUUID().toString(),
                DevicePlatform.ANDROID,
            )
            harness.deviceInstallationRepository.seed(
                user.id,
                UUID.randomUUID().toString(),
                DevicePlatform.IOS,
            )
            val otherUser =
                harness.repository.seedVerifiedUser(
                    email = "other-user@example.com",
                    password = oldPassword,
                    verified = true,
                )
            harness.deviceInstallationRepository.seed(
                otherUser.id,
                UUID.randomUUID().toString(),
                DevicePlatform.ANDROID,
            )
            val token = harness.requestPasswordResetToken(user.email)

            val result = harness.service.confirmPasswordReset(token, newPassword)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(assertNotNull(harness.repository.findUserById(user.id)).isEmailVerified)
            assertTrue(harness.deviceInstallationRepository.findAllForUser(user.id).isEmpty())
            assertEquals(1, harness.deviceInstallationRepository.findAllForUser(otherUser.id).size)
            val syncChange =
                harness.syncService.recorded.single {
                    it.userId == user.id && it.entityType == SyncEntityType.USER_PROFILE
                }
            assertEquals(user.id, syncChange.entityId)
            assertEquals(SyncOperation.UPSERT, syncChange.operation)
            val completedAudit =
                harness.auditEntries.single { it.eventType == SecurityAuditEventType.PASSWORD_RESET_COMPLETED }
            assertEquals(SecurityAuditOutcome.SUCCEEDED, completedAudit.outcome)
            assertEquals(user.id, completedAudit.actorUserId)
            val verifiedAudit =
                harness.auditEntries.single { it.eventType == SecurityAuditEventType.EMAIL_VERIFICATION_COMPLETED }
            assertEquals(SecurityAuditOutcome.SUCCEEDED, verifiedAudit.outcome)
            assertEquals("PASSWORD_RESET", verifiedAudit.reasonCode)
        }
    }

    @Test
    fun `password reset validation and confirmation succeed across TOKEN_HMAC_KEY rotation`() {
        runBlocking {
            val harness = newHarness()
            val oldPassword = UUID.randomUUID().toString()
            val newPassword = "Rotated-${UUID.randomUUID()}-Pass1!"
            val user =
                harness.repository.seedVerifiedUser(
                    email = "rotated-reset@example.com",
                    password = oldPassword,
                    verified = true,
                )
            val signingSecret = UUID.randomUUID().toString()
            val oldHmacKey = UUID.randomUUID().toString()
            val newHmacKey = UUID.randomUUID().toString()
            val oldManager =
                JwtTokenManager(
                    secret = signingSecret,
                    audience = "unit-test-audience",
                    issuer = "unit-test-issuer",
                    tokenHashKey = oldHmacKey,
                )
            val rotatedManager =
                JwtTokenManager(
                    secret = signingSecret,
                    audience = "unit-test-audience",
                    issuer = "unit-test-issuer",
                    tokenHashKey = newHmacKey,
                    previousTokenHashKeys = listOf(oldHmacKey),
                )
            val service =
                testUserService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    tokenManager = rotatedManager,
                    passwordValidator = harness.passwordValidator,
                    emailValidator = StandardEmailValidator(),
                    emailOutboxRepository = harness.emailOutbox,
                    appConfig = harness.appConfig,
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                )
            val rawResetToken = UUID.randomUUID().toString()
            harness.repository.createPasswordResetToken(
                user.id,
                oldManager.hashTokenForStorage(rawResetToken),
                Instant.now().plusSeconds(3600),
            )

            val validatedEmail =
                service
                    .validatePasswordResetToken(rawResetToken)
                    .fold(onSuccess = { it }, onError = { fail("expected validate to succeed, got $it") })
            assertEquals(user.email, validatedEmail)

            service
                .confirmPasswordReset(rawResetToken, newPassword)
                .fold(onSuccess = {}, onError = { fail("expected confirm to succeed, got $it") })
            assertEquals("hashed:$newPassword", assertNotNull(harness.repository.findUserById(user.id)).passwordHash)
        }
    }
}
