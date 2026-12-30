/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user

import com.auth0.jwt.JWT
import com.mozgobolt.core.data.security.PasswordServiceImpl
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.data.database.EmailVerificationTokensTable
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import com.mozgobolt.feature.user.service.AccessTokenSessionValidatorI
import com.mozgobolt.feature.user.service.SessionRevocationBus
import com.mozgobolt.feature.user.service.VERIFICATION_RESEND_COOLDOWN_SECONDS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration

class AuthFlowIntegrationTest : RealUserServiceDatabaseTestSupport() {
    @Test
    fun `register, verify, log in and rotate refresh tokens against a real database`() {
        skipIfNoDocker()

        withRealDatabase { harness, database ->
            exerciseAuthFlow(harness.service, harness.emailOutbox)
            exerciseIdempotencyKeysTable(database)
        }
    }

    @Test
    fun `access-token validity is measured against PostgreSQL and revoked with its session family`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "access-clock@example.com",
                    name = "Access Clock",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val verificationToken =
                harness.emailOutbox.history
                    .single()
                    .rawToken
            harness.service
                .verifyEmail(verificationToken)
                .fold(onSuccess = {}, onError = { fail("verification failed: $it") })
            val auth =
                harness.service
                    .signInUser("Str0ngPassphrase1", "access-clock@example.com")
                    .fold(onSuccess = { it }, onError = { fail("sign-in failed: $it") })
            val jwt = JWT.decode(auth.accessToken)
            val userId = jwt.getClaim(AuthConstants.CLAIM_USER_ID).asLong() ?: fail("token has no user id")
            val familyId =
                jwt.getClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID).asString() ?: fail("token has no family id")
            val expiresAt = jwt.expiresAt.toInstant()
            val validator = AccessTokenSessionValidatorI(harness.userRepository, harness.tx, SessionRevocationBus())

            val remainingValidity = validator.remainingValidity(userId, familyId, expiresAt)
            assertNotNull(remainingValidity)
            assertTrue(remainingValidity > Duration.ZERO)
            assertTrue(validator.isActive(userId, familyId, expiresAt))
            val databaseNow = harness.tx.transactional { harness.userRepository.currentDatabaseTime() }
            val expiredAtDatabaseTime = databaseNow.minusSeconds(1)
            assertNull(validator.remainingValidity(userId, familyId, expiredAtDatabaseTime))

            harness.tx.transactional { harness.userRepository.revokeTokenFamily(familyId) }

            assertNull(validator.remainingValidity(userId, familyId, expiresAt))
        }
    }

    @Test
    fun `concurrent refresh within grace window returns REFRESH_ALREADY_ROTATED and preserves successor`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val password = UUID.randomUUID().toString()
            harness.service
                .createUser(
                    password = password,
                    email = "refresh-race@example.com",
                    name = "Refresh Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val original =
                harness.service
                    .signInUser(password, "refresh-race@example.com")
                    .fold(onSuccess = { it }, onError = { fail("initial sign-in failed: $it") })

            val results =
                coroutineScope {
                    listOf(
                        async(Dispatchers.IO) { harness.service.refreshToken(original.refreshToken) },
                        async(Dispatchers.IO) { harness.service.refreshToken(original.refreshToken) },
                    ).awaitAll()
                }

            assertEquals(1, results.count { it is AppResult.Success })
            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == RefreshError.REFRESH_ALREADY_ROTATED },
            )
            val rotatedToken =
                results
                    .single { it is AppResult.Success }
                    .fold(
                        onSuccess = { it.refreshToken },
                        onError = { fail("expected one successful rotation: $it") },
                    )
            val successorRotated =
                harness.service.refreshToken(rotatedToken).fold(
                    onSuccess = { it },
                    onError = { fail("successor token must remain valid after concurrent grace rejection: $it") },
                )
            assertFalse(successorRotated.refreshToken.isBlank())
        }
    }

    @Test
    fun `replaying rotated refresh token after 5s grace triggers TOKEN_REUSE_DETECTED and wipes family`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val password = UUID.randomUUID().toString()
            harness.service
                .createUser(
                    password = password,
                    email = "refresh-grace-expired@example.com",
                    name = "Grace Expired",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val original =
                harness.service
                    .signInUser(password, "refresh-grace-expired@example.com")
                    .fold(onSuccess = { it }, onError = { fail("sign-in failed: $it") })
            val rotated =
                harness.service
                    .refreshToken(original.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("refresh failed: $it") })

            val originalHash = harness.tokenManager.hashTokenForStorage(original.refreshToken)
            harness.tx.transactional {
                val sixSecondsAgo = harness.userRepository.currentDatabaseTime().minusSeconds(6)
                RefreshTokensTable.update({ RefreshTokensTable.token eq originalHash }) {
                    it[RefreshTokensTable.rotatedAt] = sixSecondsAgo
                }
            }

            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(original.refreshToken).fold(
                    onSuccess = { fail("replay after 5s grace must be rejected") },
                    onError = { it },
                ),
            )
            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(rotated.refreshToken).fold(
                    onSuccess = { fail("post-grace replay must wipe the successor token too") },
                    onError = { it },
                ),
            )
        }
    }

    @Test
    fun `replaying rotated refresh token after successor rotated wipes family immediately within 5s`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val password = UUID.randomUUID().toString()
            harness.service
                .createUser(
                    password = password,
                    email = "refresh-successor-rotated@example.com",
                    name = "Successor Rotated",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val first =
                harness.service
                    .signInUser(password, "refresh-successor-rotated@example.com")
                    .fold(onSuccess = { it }, onError = { fail("sign-in failed: $it") })
            val second =
                harness.service
                    .refreshToken(first.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("first refresh failed: $it") })
            val third =
                harness.service
                    .refreshToken(second.refreshToken)
                    .fold(onSuccess = { it }, onError = { fail("second refresh failed: $it") })

            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(first.refreshToken).fold(
                    onSuccess = { fail("replay after successor rotation must fail even within 5s") },
                    onError = { it },
                ),
            )
            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(third.refreshToken).fold(
                    onSuccess = { fail("entire family including latest token must be wiped") },
                    onError = { it },
                ),
            )
        }
    }

    @Test
    fun `replaying logged-out refresh token with null rotated_at wipes family immediately`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val password = UUID.randomUUID().toString()
            harness.service
                .createUser(
                    password = password,
                    email = "refresh-after-logout@example.com",
                    name = "After Logout",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val session =
                harness.service
                    .signInUser(password, "refresh-after-logout@example.com")
                    .fold(onSuccess = { it }, onError = { fail("sign-in failed: $it") })
            val jwt = JWT.decode(session.accessToken)
            val userId = jwt.getClaim(AuthConstants.CLAIM_USER_ID).asLong() ?: fail("missing userId")
            val familyId =
                jwt.getClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID).asString() ?: fail("missing familyId")

            harness.sessionService.logoutUser(userId = userId, familyId = familyId)

            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(session.refreshToken).fold(
                    onSuccess = { fail("logged-out token must not enter rotation grace window") },
                    onError = { it },
                ),
            )
        }
    }

    @Test
    fun `concurrent duplicate registrations return one success and one conflict without a database exception`() {
        skipIfNoDocker()

        val passwordGate =
            ConcurrentPasswordHashGate(
                delegate = PasswordServiceImpl(pepper = "integration-test-pepper"),
                parties = 2,
            )
        withRealDatabase(passwordService = passwordGate) { harness, _ ->
            val results =
                coroutineScope {
                    val registrations =
                        listOf(
                            async(Dispatchers.IO) {
                                harness.service.createUser(
                                    password = "Str0ngPassphrase1",
                                    email = "racer@example.com",
                                    name = "A",
                                    role = UserRole.BUYER,
                                )
                            },
                            async(Dispatchers.IO) {
                                harness.service.createUser(
                                    password = "Str0ngPassphrase1",
                                    email = "racer@example.com",
                                    name = "B",
                                    role = UserRole.BUYER,
                                )
                            },
                        )
                    try {
                        assertTrue(
                            withContext(Dispatchers.IO) {
                                passwordGate.bothHashesStarted.await(10, TimeUnit.SECONDS)
                            },
                            "both registration attempts must reach the database together",
                        )
                    } finally {
                        passwordGate.releaseHashes.countDown()
                    }
                    registrations.awaitAll()
                }

            assertEquals(1, results.count { it is AppResult.Success }, "exactly one registration must be created")
            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == RegisterError.ALREADY_EXISTS },
                "the database uniqueness race must map to ALREADY_EXISTS, not escape as a SQL exception",
            )
            assertNotNull(harness.tx.transactional { harness.userRepository.findUser("racer@example.com") })
            assertEquals(
                1,
                harness.emailOutbox.verificationEmails.size,
                "only the winning account queues a verification email",
            )
        }
    }

    @Test
    fun `password reset marks unverified user as verified and clears device installations in PostgreSQL`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val oldPassword = UUID.randomUUID().toString()
            val newPassword = UUID.randomUUID().toString()
            harness.service
                .createUser(
                    password = oldPassword,
                    email = "reset-verify@example.com",
                    name = "Reset Verify",
                    role = UserRole.VENDOR,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val user =
                assertNotNull(
                    harness.tx.transactional { harness.userRepository.findUser("reset-verify@example.com") },
                )
            assertFalse(user.isEmailVerified)
            harness.tx.transactional {
                harness.deviceInstallationRepository.register(
                    userId = user.id,
                    installationId = UUID.randomUUID().toString(),
                    platform = DevicePlatform.ANDROID,
                    now = Instant.now(),
                )
            }
            assertEquals(
                1,
                harness.tx.transactional { harness.deviceInstallationRepository.findAllForUser(user.id).size },
            )

            harness.service.requestPasswordReset(user.email)
            val resetToken =
                harness.emailOutbox.passwordResetEmails
                    .single()
                    .rawToken
            harness.service
                .confirmPasswordReset(resetToken, newPassword)
                .fold(onSuccess = {}, onError = { fail("password reset failed: $it") })

            val updatedUser =
                assertNotNull(
                    harness.tx.transactional { harness.userRepository.findUserById(user.id) },
                )
            assertTrue(updatedUser.isEmailVerified)
            assertTrue(
                harness.tx.transactional { harness.deviceInstallationRepository.findAllForUser(user.id).isEmpty() },
            )
            val syncPage = harness.syncService.changesSince(userId = user.id, cursor = 0L, limit = 10)
            assertTrue(
                syncPage.events.any {
                    it.entityType == SyncEntityType.USER_PROFILE &&
                        it.entityId == user.id &&
                        it.operation == SyncOperation.UPSERT
                },
            )
        }
    }
}

class UserAuthenticationConcurrencyRealDatabaseTest : RealUserServiceDatabaseTestSupport() {
    @Test
    fun `an unverified account can sign in as documented and remains unverified`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "unverified@example.com",
                    name = "Unverified",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })

            val signIn =
                harness.service
                    .signInUser(password = "Str0ngPassphrase1", email = "unverified@example.com")
                    .fold(onSuccess = { it }, onError = { fail("unverified sign-in is currently supported: $it") })

            assertTrue(signIn.accessToken.isNotBlank())
            assertFalse(
                assertNotNull(
                    harness.tx.transactional {
                        harness.userRepository.findUser("unverified@example.com")
                    },
                ).isEmailVerified,
            )
        }
    }

    @Test
    fun `refresh claim commits when the family expires before token issuance`() {
        skipIfNoDocker()

        val delegate = UserRepositoryI()
        val repository = FamilyExpiryAdvancingUserRepository(delegate)
        withRealDatabase(userRepository = repository) { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "refresh-expiry-race@example.com",
                    name = "Refresh Expiry Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val signedIn =
                harness.service
                    .signInUser("Str0ngPassphrase1", "refresh-expiry-race@example.com")
                    .fold(onSuccess = { it }, onError = { fail("initial sign-in failed: $it") })
            val userId =
                assertNotNull(
                    harness.tx.transactional {
                        delegate.findUser("refresh-expiry-race@example.com")
                    },
                ).id

            assertEquals(
                RefreshError.INVALID_CREDENTIALS,
                harness.service.refreshToken(signedIn.refreshToken).fold(
                    onSuccess = { fail("a family expired during rotation must not issue another token") },
                    onError = { it },
                ),
            )
            assertIs<TokenValidationResult.AlreadyRevoked>(
                harness.tx.transactional {
                    delegate.validateAndRevokeRefreshToken(
                        userId,
                        harness.tokenManager.hashTokenForStorage(signedIn.refreshToken),
                    )
                },
            )
        }
    }

    @Test
    fun `concurrent wrong passwords at the lockout threshold serialize against the persisted account state`() {
        skipIfNoDocker()

        val passwordGate =
            ConcurrentPasswordCheckGate(
                delegate = PasswordServiceImpl(pepper = "integration-test-pepper"),
                gatedPassword = "WrongPass1",
                parties = 2,
            )
        withRealDatabase(passwordService = passwordGate) { harness, _ ->
            val userId =
                harness.tx.transactional {
                    val user =
                        checkNotNull(
                            harness.userRepository.createUser(
                                email = "lockout-race@example.com",
                                password = passwordGate.hashPassword("CorrectPass1"),
                                name = "Lockout Race",
                                role = UserRole.BUYER,
                            ),
                        )
                    repeat(4) { harness.userRepository.recordFailedLogin(user.id, lockUntil = null) }
                    user.id
                }

            val results =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            harness.service.signInUser("WrongPass1", "lockout-race@example.com")
                        }
                    val second =
                        async(Dispatchers.IO) {
                            harness.service.signInUser("WrongPass1", "lockout-race@example.com")
                        }
                    try {
                        assertTrue(
                            withContext(Dispatchers.IO) { passwordGate.bothChecksStarted.await(10, TimeUnit.SECONDS) },
                            "both requests must run password verification concurrently outside DB and JVM locks",
                        )
                    } finally {
                        passwordGate.releaseChecks.countDown()
                    }
                    listOf(first.await(), second.await())
                }

            assertEquals(
                2,
                results.count { it is AppResult.Error && it.errorType == LoginError.ACCOUNT_LOCKED },
                "both the threshold attempt and the serialized follower must report ACCOUNT_LOCKED",
            )
            val lockedUser = assertNotNull(harness.tx.transactional { harness.userRepository.findUserById(userId) })
            assertEquals(
                5,
                lockedUser.failedLoginAttempts,
                "atomic increment-before-verify must never allow attempts beyond the lockout cap",
            )
            val databaseNow = harness.tx.transactional { harness.userRepository.currentDatabaseTime() }
            assertTrue(
                assertNotNull(lockedUser.lockedUntil).isAfter(databaseNow.plusSeconds(30)),
                "the fifth failed attempt must persist the one-minute lockout",
            )
        }
    }

    @Test
    fun `concurrent wrong passwords one below threshold serialize cleanly in PostgreSQL up to the cap`() {
        skipIfNoDocker()

        val wrongInput = UUID.randomUUID().toString()
        val validInput = UUID.randomUUID().toString()
        val passwordGate =
            ConcurrentPasswordCheckGate(
                delegate = PasswordServiceImpl(pepper = UUID.randomUUID().toString()),
                gatedPassword = wrongInput,
                parties = 2,
            )
        withRealDatabase(passwordService = passwordGate) { harness, _ ->
            val userId =
                harness.tx.transactional {
                    val user =
                        checkNotNull(
                            harness.userRepository.createUser(
                                email = "lockout-race-below@example.com",
                                password = passwordGate.hashPassword(validInput),
                                name = "Lockout Race Below",
                                role = UserRole.BUYER,
                            ),
                        )
                    repeat(3) { harness.userRepository.recordFailedLogin(user.id, lockUntil = null) }
                    user.id
                }

            val results =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            harness.service.signInUser(wrongInput, "lockout-race-below@example.com")
                        }
                    val second =
                        async(Dispatchers.IO) {
                            harness.service.signInUser(wrongInput, "lockout-race-below@example.com")
                        }
                    try {
                        assertTrue(
                            withContext(Dispatchers.IO) { passwordGate.bothChecksStarted.await(10, TimeUnit.SECONDS) },
                            "both requests must run password verification concurrently outside DB and JVM locks",
                        )
                    } finally {
                        passwordGate.releaseChecks.countDown()
                    }
                    listOf(first.await(), second.await())
                }

            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == LoginError.INVALID_CREDENTIALS },
            )
            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == LoginError.ACCOUNT_LOCKED },
            )
            val lockedUser = assertNotNull(harness.tx.transactional { harness.userRepository.findUserById(userId) })
            assertEquals(5, lockedUser.failedLoginAttempts)
            val databaseNow = harness.tx.transactional { harness.userRepository.currentDatabaseTime() }
            assertTrue(assertNotNull(lockedUser.lockedUntil).isAfter(databaseNow.plusSeconds(30)))
        }
    }

    @Test
    fun `valid credentials on the fifth threshold attempt succeed and clear lock state in PostgreSQL`() {
        skipIfNoDocker()

        val validInput = UUID.randomUUID().toString()
        val passwordService = PasswordServiceImpl(pepper = UUID.randomUUID().toString())
        withRealDatabase(passwordService = passwordService) { harness, _ ->
            val userId =
                harness.tx.transactional {
                    val user =
                        checkNotNull(
                            harness.userRepository.createUser(
                                email = "threshold-success@example.com",
                                password = passwordService.hashPassword(validInput),
                                name = "Threshold Success",
                                role = UserRole.BUYER,
                            ),
                        )
                    repeat(4) { harness.userRepository.recordFailedLogin(user.id, lockUntil = null) }
                    user.id
                }

            val auth =
                harness.service
                    .signInUser(validInput, "threshold-success@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected threshold login to succeed: $it") })

            assertTrue(auth.accessToken.isNotBlank())
            assertTrue(auth.refreshToken.isNotBlank())
            val unlocked = assertNotNull(harness.tx.transactional { harness.userRepository.findUserById(userId) })
            assertEquals(0, unlocked.failedLoginAttempts)
            assertNull(unlocked.lockedUntil)
        }
    }

    @Test
    fun `valid sign-in racing against concurrent lockout during verification is rejected without clearing lock`() {
        skipIfNoDocker()

        val validInput = UUID.randomUUID().toString()
        val wrongInput = UUID.randomUUID().toString()
        val passwordGate =
            ConcurrentPasswordCheckGate(
                delegate = PasswordServiceImpl(pepper = UUID.randomUUID().toString()),
                gatedPassword = validInput,
                parties = 1,
            )
        withRealDatabase(passwordService = passwordGate) { harness, _ ->
            val userId =
                harness.tx.transactional {
                    val user =
                        checkNotNull(
                            harness.userRepository.createUser(
                                email = "concurrent-lock-race@example.com",
                                password = passwordGate.hashPassword(validInput),
                                name = "Concurrent Lock Race",
                                role = UserRole.BUYER,
                            ),
                        )
                    repeat(3) { harness.userRepository.recordFailedLogin(user.id, lockUntil = null) }
                    user.id
                }

            val (validResult, wrongResult) =
                coroutineScope {
                    val validAttempt =
                        async(Dispatchers.IO) {
                            harness.service.signInUser(validInput, "concurrent-lock-race@example.com")
                        }
                    val wrongAttempt =
                        try {
                            assertTrue(
                                withContext(Dispatchers.IO) {
                                    passwordGate.bothChecksStarted.await(10, TimeUnit.SECONDS)
                                },
                                "valid-password attempt must reach verification gate first",
                            )
                            harness.service.signInUser(wrongInput, "concurrent-lock-race@example.com")
                        } finally {
                            passwordGate.releaseChecks.countDown()
                        }
                    validAttempt.await() to wrongAttempt
                }

            assertEquals(
                LoginError.ACCOUNT_LOCKED,
                wrongResult.fold(onSuccess = { fail("5th attempt must trigger lockout") }, onError = { it }),
            )
            assertEquals(
                LoginError.ACCOUNT_LOCKED,
                validResult.fold(
                    onSuccess = { fail("concurrent lockout must block sign-in completion") },
                    onError = { it },
                ),
            )
            val lockedUser = assertNotNull(harness.tx.transactional { harness.userRepository.findUserById(userId) })
            assertEquals(5, lockedUser.failedLoginAttempts)
            val databaseNow = harness.tx.transactional { harness.userRepository.currentDatabaseTime() }
            assertTrue(assertNotNull(lockedUser.lockedUntil).isAfter(databaseNow.plusSeconds(30)))
        }
    }
}

class UserPasswordResetRealDatabaseTest : RealUserServiceDatabaseTestSupport() {
    @Test
    fun `password reset changes the stored password and revokes refresh sessions in PostgreSQL`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            harness.service
                .createUser(
                    password = "OldPassphrase1x",
                    email = "reset-flow@example.com",
                    name = "Reset Flow",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val oldSession =
                harness.service
                    .signInUser("OldPassphrase1x", "reset-flow@example.com")
                    .fold(onSuccess = { it }, onError = { fail("initial sign-in failed: $it") })

            harness.service.requestPasswordReset("reset-flow@example.com")
            val resetToken =
                harness.emailOutbox.passwordResetEmails
                    .single()
                    .rawToken
            harness.service
                .confirmPasswordReset(resetToken, "NewPassphrase2x")
                .fold(onSuccess = {}, onError = { fail("password reset failed: $it") })

            assertEquals(
                PasswordResetError.INVALID_TOKEN,
                harness.service.validatePasswordResetToken(resetToken).fold(
                    onSuccess = { fail("a consumed reset token must not validate") },
                    onError = { it },
                ),
            )
            assertEquals(
                LoginError.INVALID_CREDENTIALS,
                harness.service.signInUser("OldPassphrase1x", "reset-flow@example.com").fold(
                    onSuccess = { fail("the old password must stop authenticating") },
                    onError = { it },
                ),
            )
            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(oldSession.refreshToken).fold(
                    onSuccess = { fail("the old refresh session must be revoked") },
                    onError = { it },
                ),
            )
            harness.service
                .signInUser("NewPassphrase2x", "reset-flow@example.com")
                .fold(onSuccess = {}, onError = { fail("the new password must authenticate: $it") })
        }
    }

    @Test
    fun `reset-token expiry is evaluated using PostgreSQL time`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val user =
                harness.tx.transactional {
                    harness.userRepository.createUser(
                        email = "reset-expiry@example.com",
                        password = "already-hashed",
                        name = "Reset Expiry",
                        role = UserRole.BUYER,
                    ) ?: fail("user creation failed")
                }
            val token = "expired-reset-token"
            val tokenHash = harness.tokenManager.hashTokenForStorage(token)
            val expiresAt =
                harness.tx.transactional {
                    harness.userRepository.currentDatabaseTime().minusSeconds(1)
                }
            harness.tx.transactional {
                harness.userRepository.createPasswordResetToken(user.id, tokenHash, expiresAt)
            }

            assertEquals(
                PasswordResetError.EXPIRED_TOKEN,
                harness.service.validatePasswordResetToken(token).fold(
                    onSuccess = { fail("an expired token must not validate") },
                    onError = { it },
                ),
            )
        }
    }

    @Test
    fun `failed password update rolls back reset token consumption and session revocation`() {
        skipIfNoDocker()

        val realRepository = UserRepositoryI()
        val failingRepository = FailingPasswordUpdateRepository(realRepository)
        withRealDatabase(userRepository = failingRepository) { harness, _ ->
            harness.service
                .createUser(
                    password = "OldPassphrase1x",
                    email = "reset-rollback@example.com",
                    name = "Reset Rollback",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val user =
                assertNotNull(
                    harness.tx.transactional {
                        realRepository.findUser("reset-rollback@example.com")
                    },
                )
            val oldSession =
                harness.service
                    .signInUser("OldPassphrase1x", user.email)
                    .fold(onSuccess = { it }, onError = { fail("initial sign-in failed: $it") })
            harness.service.requestPasswordReset(user.email)
            val resetToken =
                harness.emailOutbox.passwordResetEmails
                    .single()
                    .rawToken

            assertFailsWith<IllegalStateException> {
                harness.service.confirmPasswordReset(resetToken, "NewPassphrase2x")
            }

            val persistedToken =
                assertNotNull(
                    harness.tx.transactional {
                        realRepository.findPasswordResetToken(harness.tokenManager.hashTokenForStorage(resetToken))
                    },
                )
            assertFalse(persistedToken.used, "failed password update must roll back the token claim")
            assertEquals(
                user.passwordHash,
                harness.tx.transactional { realRepository.findUserById(user.id)?.passwordHash },
                "failed password update must preserve the existing password hash",
            )
            assertTrue(
                harness.tx.transactional {
                    realRepository.validateAndRevokeRefreshToken(
                        userId = user.id,
                        token = harness.tokenManager.hashTokenForStorage(oldSession.refreshToken),
                    ) is TokenValidationResult.Valid
                },
                "failed reset must leave the pre-existing refresh session active",
            )
        }
    }

    @Test
    fun `concurrent password reset confirmation consumes the token at most once`() {
        skipIfNoDocker()

        val delegate = UserRepositoryI()
        val repository = CoordinatedPasswordResetReadRepository(delegate, firstReadParties = 2)
        withRealDatabase(userRepository = repository) { harness, _ ->
            harness.service
                .createUser(
                    password = "OldPassphrase1x",
                    email = "reset-race@example.com",
                    name = "Reset Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            harness.service.requestPasswordReset("reset-race@example.com")
            val resetToken =
                harness.emailOutbox.passwordResetEmails
                    .single()
                    .rawToken

            val results =
                coroutineScope {
                    listOf(
                        async(Dispatchers.IO) { harness.service.confirmPasswordReset(resetToken, "NewPassphrase2x") },
                        async(Dispatchers.IO) { harness.service.confirmPasswordReset(resetToken, "OtherPassphrase3x") },
                    ).awaitAll()
                }

            assertEquals(1, results.count { it is AppResult.Success })
            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == PasswordResetError.INVALID_TOKEN },
                "the losing concurrent confirmation must see the consumed token, not update the password again",
            )
        }
    }

    @Test
    fun `concurrent password reset requests leave exactly one active token`() {
        skipIfNoDocker()

        val repository = PausingFirstUserLockRepository(UserRepositoryI())
        withRealDatabase(userRepository = repository) { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "reset-request-race@example.com",
                    name = "Reset Request Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            repository.arm()

            val jobs =
                coroutineScope {
                    val requests =
                        listOf(
                            async(Dispatchers.IO) {
                                harness.service.requestPasswordReset("reset-request-race@example.com")
                            },
                            async(Dispatchers.IO) {
                                harness.service.requestPasswordReset("reset-request-race@example.com")
                            },
                        )
                    try {
                        assertTrue(repository.firstLockAcquired.awaitWithinTimeout())
                        assertTrue(repository.secondLockAttempted.awaitWithinTimeout())
                    } finally {
                        repository.releaseFirstLock.complete(Unit)
                    }
                    requests.awaitAll()
                }

            assertEquals(2, jobs.size)
            val tokens = harness.emailOutbox.passwordResetEmails.map { it.rawToken }
            assertEquals(
                1,
                tokens.size,
                "row-locked cooldown suppresses duplicate password-reset issuance under concurrency",
            )
            assertIs<AppResult.Success<*>>(harness.service.validatePasswordResetToken(tokens.single()))
        }
    }
}

class UserEmailVerificationRealDatabaseTest : RealUserServiceDatabaseTestSupport() {
    @Test
    fun `concurrent verification requests consume one token exactly once`() {
        skipIfNoDocker()

        val repository = CoordinatedVerificationReadRepository(UserRepositoryI(), firstReadParties = 2)
        withRealDatabase(userRepository = repository) { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "verify-race@example.com",
                    name = "Verify Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val token =
                harness.emailOutbox.verificationEmails
                    .single()
                    .rawToken

            val results =
                coroutineScope {
                    listOf(
                        async(Dispatchers.IO) { harness.service.verifyEmail(token) },
                        async(Dispatchers.IO) { harness.service.verifyEmail(token) },
                    ).awaitAll()
                }

            assertEquals(1, results.count { it is AppResult.Success })
            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == VerifyEmailError.INVALID_TOKEN },
            )
            assertTrue(
                assertNotNull(
                    harness.tx.transactional {
                        harness.userRepository.findUser("verify-race@example.com")
                    },
                ).isEmailVerified,
            )
        }
    }

    @Test
    fun `concurrent verification resends leave only one newly issued token active`() {
        skipIfNoDocker()

        val repository = PausingFirstUserLockRepository(UserRepositoryI())
        withRealDatabase(userRepository = repository) { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "resend-race@example.com",
                    name = "Resend Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val userId =
                assertNotNull(
                    harness.tx.transactional { harness.userRepository.findUser("resend-race@example.com") },
                ).id
            // Age registration's initial token past the resend cooldown so the concurrent race enters issuance.
            harness.tx.transactional {
                val expiredCooldown =
                    harness.userRepository
                        .currentDatabaseTime()
                        .minusSeconds(VERIFICATION_RESEND_COOLDOWN_SECONDS + 5)
                EmailVerificationTokensTable.update({ EmailVerificationTokensTable.userId eq userId }) {
                    it[EmailVerificationTokensTable.createdAt] = expiredCooldown
                }
            }
            repository.arm()

            val requests =
                coroutineScope {
                    val resends =
                        listOf(
                            async(Dispatchers.IO) { harness.service.resendVerificationEmail(userId) },
                            async(Dispatchers.IO) { harness.service.resendVerificationEmail(userId) },
                        )
                    try {
                        assertTrue(repository.firstLockAcquired.awaitWithinTimeout())
                        assertTrue(repository.secondLockAttempted.awaitWithinTimeout())
                    } finally {
                        repository.releaseFirstLock.complete(Unit)
                    }
                    resends.awaitAll()
                }

            assertEquals(1, requests.count { it is AppResult.Success })
            assertEquals(
                1,
                requests.count {
                    it is AppResult.Error && it.errorType == VerifyEmailError.COOLDOWN_ACTIVE
                },
            )
            val tokens = harness.emailOutbox.verificationEmails.map { it.rawToken }
            assertEquals(2, tokens.size)
            val states =
                tokens.map { rawToken ->
                    harness.tx.transactional {
                        harness.userRepository
                            .findVerificationToken(
                                harness.tokenManager.hashTokenForStorage(rawToken),
                            )?.used
                    }
                }
            assertEquals(true, states.first(), "registration's original verification token must be invalidated")
            assertEquals(1, states.count { it == false }, "only the latest resend token should remain usable")
        }
    }
}

class UserSessionRealDatabaseTest : RealUserServiceDatabaseTestSupport() {
    @Test
    fun `logout all serializes with refresh and revokes a token issued by the in-flight refresh`() {
        skipIfNoDocker()

        val repository = PausingFirstUserLockRepository(UserRepositoryI())
        withRealDatabase(userRepository = repository) { harness, _ ->
            harness.service
                .createUser(
                    password = "Str0ngPassphrase1",
                    email = "logout-refresh-race@example.com",
                    name = "Logout Refresh Race",
                    role = UserRole.BUYER,
                ).fold(onSuccess = {}, onError = { fail("registration failed: $it") })
            val userId =
                assertNotNull(
                    harness.tx.transactional { harness.userRepository.findUser("logout-refresh-race@example.com") },
                ).id
            val session =
                harness.service
                    .signInUser("Str0ngPassphrase1", "logout-refresh-race@example.com")
                    .fold(onSuccess = { it }, onError = { fail("initial sign-in failed: $it") })
            repository.arm()

            val rotated =
                coroutineScope {
                    val refresh = async(Dispatchers.IO) { harness.service.refreshToken(session.refreshToken) }
                    try {
                        assertTrue(repository.firstLockAcquired.awaitWithinTimeout())
                        val logout = async(Dispatchers.IO) { harness.sessionService.logoutAllSessions(userId) }
                        assertTrue(repository.secondLockAttempted.awaitWithinTimeout())
                        repository.releaseFirstLock.complete(Unit)
                        val rotatedToken =
                            refresh.await().fold(
                                onSuccess = { it },
                                onError = { fail("refresh should commit before logout-all: $it") },
                            )
                        logout.await()
                        rotatedToken
                    } finally {
                        repository.releaseFirstLock.complete(Unit)
                    }
                }

            assertEquals(
                RefreshError.TOKEN_REUSE_DETECTED,
                harness.service.refreshToken(rotated.refreshToken).fold(
                    onSuccess = { fail("logout-all must revoke the refresh token created by the concurrent rotation") },
                    onError = { it },
                ),
            )
        }
    }
}

private class FamilyExpiryAdvancingUserRepository(
    private val delegate: UserRepository,
) : UserRepository by delegate {
    private var databaseNowAfterRefreshClaim: Instant? = null

    override suspend fun currentDatabaseTime(): Instant = databaseNowAfterRefreshClaim ?: delegate.currentDatabaseTime()

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
        callerDpopJkt: String?,
    ): TokenValidationResult {
        val result = delegate.validateAndRevokeRefreshToken(userId, candidateTokenHashes, callerDpopJkt)
        if (result is TokenValidationResult.Valid) {
            databaseNowAfterRefreshClaim = result.familyExpiresAt
        }
        return result
    }
}

private class ConcurrentPasswordCheckGate(
    private val delegate: PasswordService,
    private val gatedPassword: String,
    parties: Int,
) : PasswordService {
    val bothChecksStarted = CountDownLatch(parties)
    val releaseChecks = CountDownLatch(1)

    override suspend fun hashPassword(password: String): String = delegate.hashPassword(password)

    override suspend fun verifyPassword(
        password: String,
        hash: String,
    ): Boolean {
        if (password == gatedPassword) {
            bothChecksStarted.countDown()
            check(releaseChecks.await(10, TimeUnit.SECONDS)) { "password-check gate timed out" }
        }
        return delegate.verifyPassword(password, hash)
    }
}

private class ConcurrentPasswordHashGate(
    private val delegate: PasswordService,
    parties: Int,
) : PasswordService {
    val bothHashesStarted = CountDownLatch(parties)
    val releaseHashes = CountDownLatch(1)

    override suspend fun hashPassword(password: String): String {
        bothHashesStarted.countDown()
        check(releaseHashes.await(10, TimeUnit.SECONDS)) { "password-hash gate timed out" }
        return delegate.hashPassword(password)
    }

    override suspend fun verifyPassword(
        password: String,
        hash: String,
    ): Boolean = delegate.verifyPassword(password, hash)
}

private class FailingPasswordUpdateRepository(
    delegate: UserRepository,
) : UserRepository by delegate {
    override suspend fun updatePassword(
        userId: Long,
        newPasswordHash: String,
    ) = error("simulated password update failure")
}

private class CoordinatedPasswordResetReadRepository(
    private val delegate: UserRepository,
    private val firstReadParties: Int,
) : UserRepository by delegate {
    private val firstReads = AtomicInteger()
    private val firstReadsBarrier = SuspendBarrier(firstReadParties)

    override suspend fun findPasswordResetToken(token: String) =
        delegate.findPasswordResetToken(token).also {
            if (firstReads.incrementAndGet() <= firstReadParties) {
                firstReadsBarrier.await()
            }
        }
}

private class CoordinatedVerificationReadRepository(
    private val delegate: UserRepository,
    private val firstReadParties: Int,
) : UserRepository by delegate {
    private val firstReads = AtomicInteger()
    private val firstReadsBarrier = SuspendBarrier(firstReadParties)

    override suspend fun findVerificationToken(token: String) =
        delegate.findVerificationToken(token).also {
            if (firstReads.incrementAndGet() <= firstReadParties) {
                firstReadsBarrier.await()
            }
        }
}

private class PausingFirstUserLockRepository(
    private val delegate: UserRepository,
) : UserRepository by delegate {
    private val lockCalls = AtomicInteger()
    private val armed = AtomicBoolean()
    val firstLockAcquired = CompletableDeferred<Unit>()
    val secondLockAttempted = CompletableDeferred<Unit>()
    val releaseFirstLock = CompletableDeferred<Unit>()

    fun arm() {
        armed.set(true)
    }

    override suspend fun findUserByIdForUpdate(userId: Long): User? {
        if (!armed.get()) return delegate.findUserByIdForUpdate(userId)

        val call = lockCalls.incrementAndGet()
        if (call == 2) secondLockAttempted.complete(Unit)
        val user = delegate.findUserByIdForUpdate(userId)
        if (call == 1) {
            firstLockAcquired.complete(Unit)
            withTimeout(10_000) { releaseFirstLock.await() }
        }
        return user
    }
}

private suspend fun CompletableDeferred<Unit>.awaitWithinTimeout(): Boolean =
    withTimeout(10_000) {
        await()
        true
    }

private class SuspendBarrier(
    private val parties: Int,
) {
    private val arrivals = AtomicInteger()
    private val open = CompletableDeferred<Unit>()

    suspend fun await() {
        if (arrivals.incrementAndGet() == parties) open.complete(Unit)
        withTimeout(10_000) { open.await() }
    }
}
