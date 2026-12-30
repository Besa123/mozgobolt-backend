/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.isLockedAt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class UserServiceSignInTest {
    @Test
    fun `signing in with correct credentials succeeds and issues tokens`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")

            val result = harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            val response = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertTrue(response.accessToken.isNotBlank())
            assertTrue(response.refreshToken.isNotBlank())
        }
    }

    @Test
    fun `an unverified account can sign in as documented`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "unverified@example.com",
                    password = "Str0ngPass",
                    verified = false,
                )

            val result = harness.service.signInUser(password = "Str0ngPass", email = user.email)

            result.fold(onSuccess = {}, onError = { fail("unverified sign-in is currently supported: $it") })
            assertEquals(false, assertNotNull(harness.repository.findUserById(user.id)).isEmailVerified)
        }
    }

    @Test
    fun `signing in with a different case and surrounding whitespace on the email still succeeds`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")

            val result = harness.service.signInUser(password = "Str0ngPass", email = "  User@Example.COM  ")

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    @Test
    fun `signing in with an unknown email fails without revealing that`() {
        runBlocking {
            val harness = newHarness()

            val result = harness.service.signInUser(password = "Str0ngPass", email = "nobody@example.com")

            assertError(LoginError.INVALID_CREDENTIALS, result)
        }
    }

    @Test
    fun `signing in with an unknown email still runs a password check to avoid a timing oracle`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "real-user@example.com", password = "Str0ngPass")

            harness.service.signInUser(password = "irrelevant-password", email = "unknown@example.com")
            val callsForUnknownUser = harness.passwordService.verifyCallCount

            harness.service.signInUser(password = "wrong-password", email = "real-user@example.com")
            val callsForKnownUser = harness.passwordService.verifyCallCount - callsForUnknownUser

            assertEquals(
                callsForKnownUser,
                callsForUnknownUser,
                "expected the unknown-account path to perform the same number of password checks " +
                    "as the known-account-wrong-password path",
            )
        }
    }

    @Test
    fun `signing in with the wrong password records a failed attempt`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")

            val result = harness.service.signInUser(password = "wrong-password", email = "user@example.com")

            assertError(LoginError.INVALID_CREDENTIALS, result)
            assertEquals(1, assertNotNull(harness.repository.findUserById(user.id)).failedLoginAttempts)
        }
    }

    @Test
    fun `enough failed attempts locks the account`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = databaseNow

            repeat(5) {
                harness.service.signInUser(password = "wrong-password", email = "user@example.com")
            }
            val result = harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            assertError(LoginError.ACCOUNT_LOCKED, result)
            val lockedUser = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals(databaseNow.plusSeconds(60), lockedUser.lockedUntil)
            assertTrue(lockedUser.isLockedAt(databaseNow))
        }
    }

    @Test
    fun `a locked account rejects even the correct password`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            repeat(5) {
                harness.service.signInUser(password = "wrong-password", email = "user@example.com")
            }

            val result = harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            assertError(LoginError.ACCOUNT_LOCKED, result)
        }
    }

    @Test
    fun `a successful login resets the failed attempt counter`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            harness.service.signInUser(password = "wrong-password", email = "user@example.com")

            harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            assertEquals(0, assertNotNull(harness.repository.findUserById(user.id)).failedLoginAttempts)
        }
    }

    @Test
    fun `a correct password is accepted after lockout expiry and clears lock state`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            repeat(5) {
                harness.repository.recordFailedLogin(user.id, lockUntil = Instant.now().minusSeconds(1))
            }

            val result = harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            result.fold(onSuccess = {}, onError = { fail("expired lockout should permit login: $it") })
            val unlocked = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals(0, unlocked.failedLoginAttempts)
            assertEquals(null, unlocked.lockedUntil)
        }
    }

    @Test
    fun `a lockout that is active by database time is not bypassed by a fast application clock`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val applicationNow = Instant.now()
            harness.repository.databaseNow = applicationNow.minusSeconds(10)
            harness.repository.recordFailedLogin(user.id, lockUntil = applicationNow.minusSeconds(5))

            val result = harness.service.signInUser(password = "Str0ngPass", email = user.email)

            assertError(LoginError.ACCOUNT_LOCKED, result)
        }
    }

    @Test
    fun `an expired database lockout does not block sign-in on a slow application clock`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val applicationNow = Instant.now()
            harness.repository.databaseNow = applicationNow.plusSeconds(10)
            harness.repository.recordFailedLogin(user.id, lockUntil = applicationNow.plusSeconds(5))

            val result = harness.service.signInUser(password = "Str0ngPass", email = user.email)

            result.fold(onSuccess = {}, onError = { fail("database-expired lockout should permit login: $it") })
        }
    }

    @Test
    fun `a correct password cannot create a session after the account becomes locked during verification`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val applicationNow = Instant.now()
            harness.repository.databaseNow = applicationNow.minusSeconds(10)
            harness.repository.lockUntilOnNextLockedUserRead = applicationNow.minusSeconds(5)
            harness.repository.failedLoginAttemptsOnNextLockedUserRead = 5

            val result = harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            assertError(LoginError.ACCOUNT_LOCKED, result)
            assertEquals(5, assertNotNull(harness.repository.findUserById(user.id)).failedLoginAttempts)
        }
    }

    @Test
    fun `sign in rejects a password that changed after the initial credential read`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "OldPassphrase1x")
            harness.repository.passwordHashOnNextLockedUserRead = "hashed:NewPassphrase2x"

            val result = harness.service.signInUser(password = "OldPassphrase1x", email = "user@example.com")

            assertError(LoginError.INVALID_CREDENTIALS, result)
        }
    }

    @Test
    fun `sign in rejects a user deleted after the initial credential read`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            harness.repository.returnNullOnNextLockedUserRead = true

            val result = harness.service.signInUser(password = "Str0ngPass", email = "user@example.com")

            assertError(LoginError.INVALID_CREDENTIALS, result)
        }
    }

    @Test
    fun `a locked account still invokes password verification without incrementing failure count`() {
        runBlocking {
            val harness = newHarness()
            val candidateInput = UUID.randomUUID().toString()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = candidateInput)
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = databaseNow
            repeat(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK) {
                harness.repository.recordFailedLogin(user.id, lockUntil = databaseNow.plusSeconds(60))
            }
            val verifyCallsBefore = harness.passwordService.verifyCallCount

            val result = harness.service.signInUser(password = candidateInput, email = user.email)

            assertError(LoginError.ACCOUNT_LOCKED, result)
            assertEquals(verifyCallsBefore + 1, harness.passwordService.verifyCallCount)
            assertEquals(
                LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK,
                assertNotNull(harness.repository.findUserById(user.id)).failedLoginAttempts,
            )
        }
    }

    @Test
    fun `failed login attempt is persisted before password verification executes and survives abort`() {
        runBlocking {
            val base = newHarness()
            val validInput = UUID.randomUUID().toString()
            val wrongInput = UUID.randomUUID().toString()
            val user = base.repository.seedVerifiedUser(email = "user@example.com", password = validInput)
            var observedAttemptsDuringVerify: Int? = null
            var abortNextVerify = false
            val observingPasswordService =
                object : PasswordService {
                    override suspend fun hashPassword(password: String): String = "hashed:$password"

                    override suspend fun verifyPassword(
                        password: String,
                        hash: String,
                    ): Boolean {
                        observedAttemptsDuringVerify = base.repository.findUserById(user.id)?.failedLoginAttempts
                        if (abortNextVerify) throw CancellationException("simulated client abort")
                        return hash == "hashed:$password"
                    }
                }
            val service =
                testUserService(
                    userRepository = base.repository,
                    passwordService = observingPasswordService,
                    tokenManager = base.tokenManager,
                    passwordValidator = base.passwordValidator,
                    emailValidator = StandardEmailValidator(),
                    emailOutboxRepository = base.emailOutbox,
                    appConfig = base.appConfig,
                    syncService = base.syncService,
                    tx = NoopTransactionalRunner(),
                )

            val firstResult = service.signInUser(password = wrongInput, email = user.email)
            assertError(LoginError.INVALID_CREDENTIALS, firstResult)
            assertEquals(1, observedAttemptsDuringVerify)

            abortNextVerify = true
            assertFailsWith<CancellationException> {
                service.signInUser(password = wrongInput, email = user.email)
            }
            assertEquals(2, assertNotNull(base.repository.findUserById(user.id)).failedLoginAttempts)
        }
    }

    @Test
    fun `valid credentials on the lockout threshold attempt succeed and clear lock state`() {
        runBlocking {
            val harness = newHarness()
            val validInput = UUID.randomUUID().toString()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = validInput)
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = databaseNow
            repeat(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK - 1) {
                harness.repository.recordFailedLogin(user.id, lockUntil = null)
            }

            val result = harness.service.signInUser(password = validInput, email = user.email)

            val response = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertTrue(response.accessToken.isNotBlank())
            assertTrue(response.refreshToken.isNotBlank())
            val unlocked = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals(0, unlocked.failedLoginAttempts)
            assertNull(unlocked.lockedUntil)
        }
    }

    @Test
    fun `expired lockout preserves progressive failure count on a subsequent wrong attempt`() {
        runBlocking {
            val harness = newHarness()
            val validInput = UUID.randomUUID().toString()
            val wrongInput = UUID.randomUUID().toString()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = validInput)
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = databaseNow
            repeat(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK) {
                harness.repository.recordFailedLogin(user.id, lockUntil = databaseNow.minusSeconds(1))
            }

            val result = harness.service.signInUser(password = wrongInput, email = user.email)

            assertError(LoginError.ACCOUNT_LOCKED, result)
            val updated = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 1, updated.failedLoginAttempts)
            assertEquals(databaseNow.plusSeconds(120), updated.lockedUntil)
        }
    }

    @Test
    fun `a concurrent lockout update during threshold verification blocks sign-in without resetting lock state`() {
        runBlocking {
            val harness = newHarness()
            val validInput = UUID.randomUUID().toString()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = validInput)
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = databaseNow
            repeat(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK - 1) {
                harness.repository.recordFailedLogin(user.id, lockUntil = null)
            }
            val concurrentLockUntil = databaseNow.plusSeconds(120)
            harness.repository.lockUntilOnNextLockedUserRead = concurrentLockUntil
            harness.repository.failedLoginAttemptsOnNextLockedUserRead = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 1

            val result = harness.service.signInUser(password = validInput, email = user.email)

            assertError(LoginError.ACCOUNT_LOCKED, result)
            val lockedUser = assertNotNull(harness.repository.findUserById(user.id))
            assertEquals(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 1, lockedUser.failedLoginAttempts)
            assertEquals(concurrentLockUntil, lockedUser.lockedUntil)
        }
    }
}
