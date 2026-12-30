/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.feature.user.domain.model.RefreshError
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class UserServiceRefreshTokenTest {
    @Test
    fun `refresh follows persisted session expiry when the application clock is ahead within leeway`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            val appClockNow = databaseNow.plusSeconds(15)
            val tokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = "unit-test-audience",
                    issuer = "unit-test-issuer",
                    clock = Clock.fixed(appClockNow, ZoneOffset.UTC),
                )
            val service =
                testUserService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    tokenManager = tokenManager,
                    passwordValidator = harness.passwordValidator,
                    emailValidator = StandardEmailValidator(),
                    emailOutboxRepository = harness.emailOutbox,
                    appConfig = harness.appConfig,
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                )
            val generated =
                tokenManager.generateRefreshToken(
                    userId = user.id,
                    issuedAt = databaseNow.minus(Duration.ofDays(7)).plusSeconds(5),
                )
            harness.repository.databaseNow = databaseNow
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = tokenManager.hashTokenForStorage(generated.token),
                familyId = "database-clock-family",
                tokenExpiresAt = generated.expiresAt,
                familyExpiresAt = generated.expiresAt,
            )

            assertTrue(generated.expiresAt.isBefore(appClockNow))
            assertTrue(generated.expiresAt.isAfter(databaseNow))
            val refreshed =
                service
                    .refreshToken(generated.token)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            assertNotEquals(generated.token, refreshed.refreshToken)
            assertEquals(
                listOf(
                    generated.expiresAt to generated.expiresAt,
                    generated.expiresAt to generated.expiresAt,
                ),
                harness.repository.storedRefreshTokenExpirations,
            )
        }
    }

    @Test
    fun `refresh is rejected when the application clock is more than 30s ahead of token expiry`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            val appClockNow = databaseNow.plusSeconds(45)
            val tokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = "unit-test-audience",
                    issuer = "unit-test-issuer",
                    clock = Clock.fixed(appClockNow, ZoneOffset.UTC),
                )
            val service =
                testUserService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    tokenManager = tokenManager,
                    passwordValidator = harness.passwordValidator,
                    emailValidator = StandardEmailValidator(),
                    emailOutboxRepository = harness.emailOutbox,
                    appConfig = harness.appConfig,
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                )
            val generated =
                tokenManager.generateRefreshToken(
                    userId = user.id,
                    issuedAt = databaseNow.minus(Duration.ofDays(7)).plusSeconds(5),
                )
            harness.repository.databaseNow = databaseNow
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = tokenManager.hashTokenForStorage(generated.token),
                familyId = "database-clock-family",
                tokenExpiresAt = generated.expiresAt,
                familyExpiresAt = generated.expiresAt,
            )

            assertTrue(generated.expiresAt.isAfter(databaseNow))
            assertError(RefreshError.INVALID_CREDENTIALS, service.refreshToken(generated.token))
        }
    }

    @Test
    fun `sign-in and refresh persist JWT expiries from PostgreSQL issue time`() {
        runBlocking {
            val harness = newHarness()
            val firstIssueTime = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = firstIssueTime
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")

            val signedIn =
                harness.service
                    .signInUser(password = "Str0ngPass", email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val initialRefreshToken = harness.tokenManager.generatedRefreshTokens.single()

            assertEquals(initialRefreshToken.token, signedIn.refreshToken)
            assertEquals(firstIssueTime, harness.tokenManager.lastAccessTokenIssuedAt)
            assertEquals(
                listOf(initialRefreshToken.expiresAt to initialRefreshToken.expiresAt),
                harness.repository.storedRefreshTokenExpirations,
            )

            val refreshIssueTime = firstIssueTime.plusSeconds(60)
            harness.repository.databaseNow = refreshIssueTime
            val refreshed =
                harness.service
                    .refreshToken(signedIn.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val rotatedRefreshToken = harness.tokenManager.generatedRefreshTokens.last()

            assertEquals(rotatedRefreshToken.token, refreshed.refreshToken)
            assertEquals(refreshIssueTime, harness.tokenManager.lastAccessTokenIssuedAt)
            assertEquals(initialRefreshToken.expiresAt, rotatedRefreshToken.expiresAt)
            assertEquals(
                listOf(
                    initialRefreshToken.expiresAt to initialRefreshToken.expiresAt,
                    rotatedRefreshToken.expiresAt to initialRefreshToken.expiresAt,
                ),
                harness.repository.storedRefreshTokenExpirations,
            )
        }
    }

    @Test
    fun `refresh is rejected at the fixed family expiry boundary`() {
        runBlocking {
            val harness = newHarness()
            val issueTime = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = issueTime
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val signedIn =
                harness.service
                    .signInUser(password = "Str0ngPass", email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyExpiresAt =
                harness.tokenManager.generatedRefreshTokens
                    .single()
                    .expiresAt
            harness.repository.databaseNow = familyExpiresAt

            assertError(
                RefreshError.INVALID_CREDENTIALS,
                harness.service.refreshToken(signedIn.refreshToken),
            )
            assertEquals(1, harness.tokenManager.generatedRefreshTokens.size)
        }
    }

    @Test
    fun `refresh is rejected at the individual token expiry while its family remains active`() {
        runBlocking {
            val harness = newHarness()
            val issueTime = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = issueTime
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val rawToken = "refresh:${user.id}:token-expiry-boundary"
            val tokenExpiresAt = issueTime.plusSeconds(60)
            val familyExpiresAt = issueTime.plusSeconds(120)
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = harness.tokenManager.hashTokenForStorage(rawToken),
                familyId = "active-family",
                tokenExpiresAt = tokenExpiresAt,
                familyExpiresAt = familyExpiresAt,
            )
            harness.repository.databaseNow = tokenExpiresAt

            assertError(RefreshError.INVALID_CREDENTIALS, harness.service.refreshToken(rawToken))
        }
    }

    @Test
    fun `refresh does not mint a token if its family expires during rotation`() {
        runBlocking {
            val harness = newHarness()
            val issueTime = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = issueTime
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val signedIn =
                harness.service
                    .signInUser(password = "Str0ngPass", email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyExpiresAt =
                harness.tokenManager.generatedRefreshTokens
                    .single()
                    .expiresAt
            harness.repository.databaseNowAfterNextRefreshTokenClaim = familyExpiresAt

            assertError(RefreshError.INVALID_CREDENTIALS, harness.service.refreshToken(signedIn.refreshToken))
            assertEquals(1, harness.tokenManager.generatedRefreshTokens.size)
        }
    }

    @Test
    fun `refreshing rotates the token and revokes the old one`() {
        runBlocking {
            val harness = newHarness()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val signIn =
                harness.service
                    .signInUser(password = "Str0ngPass", email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            val refreshed =
                harness.service
                    .refreshToken(signIn.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            assertNotEquals(signIn.refreshToken, refreshed.refreshToken)
        }
    }

    @Test
    fun `reusing an already-rotated refresh token after grace period is detected and revokes the whole family`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val start = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = start
            harness.repository.seedVerifiedUser(email = "user@example.com", password = password)
            val signIn =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val rotated =
                harness.service
                    .refreshToken(signIn.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            harness.repository.databaseNow = start.plusSeconds(5)
            val reuseResult = harness.service.refreshToken(signIn.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, reuseResult)
            val reuseAudit =
                harness.auditEntries.single { it.eventType == SecurityAuditEventType.TOKEN_REFRESH_REUSE_DETECTED }
            assertEquals(SecurityAuditOutcome.DENIED, reuseAudit.outcome)
            assertEquals("TOKEN_REUSE_DETECTED", reuseAudit.reasonCode)

            val secondUseOfRotated = harness.service.refreshToken(rotated.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, secondUseOfRotated)
        }
    }

    @Test
    fun `replaying rotated refresh token within 5s grace returns REFRESH_ALREADY_ROTATED and keeps successor valid`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val start = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = start
            harness.repository.seedVerifiedUser(email = "user@example.com", password = password)
            val signIn =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val rotated =
                harness.service
                    .refreshToken(signIn.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            harness.repository.databaseNow = start.plusSeconds(4).plusMillis(999)
            val concurrentReplay = harness.service.refreshToken(signIn.refreshToken)
            assertError(RefreshError.REFRESH_ALREADY_ROTATED, concurrentReplay)
            assertTrue(
                harness.auditEntries.none { it.eventType == SecurityAuditEventType.TOKEN_REFRESH_REUSE_DETECTED },
            )

            val successorRefresh =
                harness.service
                    .refreshToken(rotated.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("successor must remain valid, got $it") })
            assertNotEquals(rotated.refreshToken, successorRefresh.refreshToken)
        }
    }

    @Test
    fun `replaying rotated token after successor is already rotated wipes family even within 5s grace`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val start = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = start
            harness.repository.seedVerifiedUser(email = "user@example.com", password = password)
            val signIn =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val firstRotated =
                harness.service
                    .refreshToken(signIn.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            harness.repository.databaseNow = start.plusSeconds(1)
            val secondRotated =
                harness.service
                    .refreshToken(firstRotated.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            harness.repository.databaseNow = start.plusSeconds(2)
            val replayOfOldest = harness.service.refreshToken(signIn.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, replayOfOldest)
            assertEquals(
                1,
                harness.auditEntries.count { it.eventType == SecurityAuditEventType.TOKEN_REFRESH_REUSE_DETECTED },
            )

            val latestResult = harness.service.refreshToken(secondRotated.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, latestResult)
        }
    }

    @Test
    fun `replaying a logged-out token triggers immediate family wipe even within 5s`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val start = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = start
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = password)
            val signIn =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyId = assertNotNullOrFail(harness.tokenManager.lastGeneratedAccessFamilyId)

            harness.sessionService.logoutUser(userId = user.id, familyId = familyId)
            harness.repository.databaseNow = start.plusSeconds(1)
            val replayAfterLogout = harness.service.refreshToken(signIn.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, replayAfterLogout)
            assertEquals(
                1,
                harness.auditEntries.count { it.eventType == SecurityAuditEventType.TOKEN_REFRESH_REUSE_DETECTED },
            )
            assertNull(harness.repository.activeTokenFamilyExpiresAt(user.id, familyId, start.plusSeconds(1)))
        }
    }

    @Test
    fun `refreshing succeeds across TOKEN_HMAC_KEY rotation when previous key is configured`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = UUID.randomUUID().toString(),
                )
            val databaseNow = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = databaseNow
            val signingSecret = UUID.randomUUID().toString()
            val oldHmacKey = UUID.randomUUID().toString()
            val newHmacKey = UUID.randomUUID().toString()

            val oldManager =
                JwtTokenManager(
                    secret = signingSecret,
                    audience = "unit-test-audience",
                    issuer = "unit-test-issuer",
                    clock = Clock.fixed(databaseNow, ZoneOffset.UTC),
                    tokenHashKey = oldHmacKey,
                )
            val rotatedManager =
                JwtTokenManager(
                    secret = signingSecret,
                    audience = "unit-test-audience",
                    issuer = "unit-test-issuer",
                    clock = Clock.fixed(databaseNow, ZoneOffset.UTC),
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
            val issuedBeforeRotation = oldManager.generateRefreshToken(userId = user.id, issuedAt = databaseNow)
            harness.repository.saveRefreshToken(
                userId = user.id,
                token = oldManager.hashTokenForStorage(issuedBeforeRotation.token),
                familyId = "pre-rotation-family",
                tokenExpiresAt = issuedBeforeRotation.expiresAt,
                familyExpiresAt = issuedBeforeRotation.expiresAt,
            )

            val refreshed =
                service
                    .refreshToken(issuedBeforeRotation.token)
                    .fold(onSuccess = { it }, onError = { fail("expected rotated refresh to succeed, got $it") })
            assertNotEquals(issuedBeforeRotation.token, refreshed.refreshToken)
        }
    }

    @Test
    fun `two separate logins are independent token families and revoking one does not affect the other`() {
        runBlocking {
            val harness = newHarness()
            val start = Instant.parse("2030-01-02T03:04:05Z")
            harness.repository.databaseNow = start
            val password = UUID.randomUUID().toString()
            harness.repository.seedVerifiedUser(email = "user@example.com", password = password)
            val firstSession =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val secondSession =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            harness.service.refreshToken(firstSession.refreshToken)
            harness.repository.databaseNow = start.plusSeconds(6)
            val reuseOfFirstSession = harness.service.refreshToken(firstSession.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, reuseOfFirstSession)

            val secondSessionRefreshed = harness.service.refreshToken(secondSession.refreshToken)
            secondSessionRefreshed.fold(onSuccess = {}, onError = { fail("unrelated session was revoked too: $it") })
        }
    }

    @Test
    fun `refreshing with garbage input fails without crashing`() {
        runBlocking {
            val harness = newHarness()

            val result = harness.service.refreshToken("not-a-real-token")

            assertError(RefreshError.INVALID_CREDENTIALS, result)
        }
    }

    @Test
    fun `a validly signed refresh token without a stored session is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser(email = "user@example.com", password = "Str0ngPass")
            val tokenWithoutSession =
                harness.tokenManager
                    .generateRefreshToken(
                        userId = user.id,
                        issuedAt = harness.repository.currentDatabaseTime(),
                    ).token

            val result = harness.service.refreshToken(tokenWithoutSession)

            assertError(RefreshError.INVALID_CREDENTIALS, result)
        }
    }

    @Test
    fun `refreshing with a token for a user that no longer exists fails cleanly`() {
        runBlocking {
            val harness = newHarness()

            val result =
                harness.service.refreshToken(
                    harness.tokenManager
                        .generateRefreshToken(
                            userId = 999,
                            issuedAt = harness.repository.currentDatabaseTime(),
                        ).token,
                )

            assertError(RefreshError.INVALID_CREDENTIALS, result)
        }
    }

    private fun <T> assertNotNullOrFail(value: T?): T = value ?: fail("expected non-null value")
}
