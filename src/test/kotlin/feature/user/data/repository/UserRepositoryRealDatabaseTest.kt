/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.repository

import com.mozgobolt.core.assertInstantMatchesPostgresPrecision
import com.mozgobolt.core.captureExecutedSql
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserRepositoryRealDatabaseTest {
    @Test
    fun `expired token records are purged after their retention boundary`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val now = Instant.parse("2026-01-31T00:00:00Z")
            val oneTimeTokenCutoff = now.minusSeconds(30 * 24 * 60 * 60)

            tx.transactional {
                repository.createVerificationToken(1, "old-verification", oneTimeTokenCutoff.minusSeconds(1))
                repository.createVerificationToken(1, "retained-verification", oneTimeTokenCutoff.plusSeconds(1))
                repository.createPasswordResetToken(1, "old-password-reset", oneTimeTokenCutoff.minusSeconds(1))
                repository.createPasswordResetToken(1, "retained-password-reset", oneTimeTokenCutoff.plusSeconds(1))
                repository.saveRefreshToken(
                    userId = 1,
                    token = "expired-family-token",
                    familyId = "expired-family",
                    tokenExpiresAt = now.minusSeconds(1),
                    familyExpiresAt = now.minusSeconds(1),
                )
                repository.saveRefreshToken(
                    userId = 1,
                    token = "active-family-token",
                    familyId = "active-family",
                    tokenExpiresAt = now.plusSeconds(60),
                    familyExpiresAt = now.plusSeconds(60),
                )
            }

            val deleted =
                tx.transactional {
                    repository.purgeExpiredAuthenticationTokens(now, oneTimeTokenCutoff)
                }

            assertEquals(3, deleted)
            assertNull(tx.transactional { repository.findVerificationToken("old-verification") })
            assertNotNull(tx.transactional { repository.findVerificationToken("retained-verification") })
            assertNull(tx.transactional { repository.findPasswordResetToken("old-password-reset") })
            assertNotNull(tx.transactional { repository.findPasswordResetToken("retained-password-reset") })
            assertEquals(1L, tx.transactional { RefreshTokensTable.selectAll().count() })
        }
    }

    @Test
    fun `contact update reports a missing user without changing another account`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val before = assertNotNull(tx.transactional { repository.findUserById(1) })
            val contactInfo =
                UserContactInfo(
                    phoneNumber = "+3612345678",
                    phoneNumberVisible = true,
                    whatsappNumber = null,
                    whatsappVisible = false,
                    viberNumber = null,
                    viberVisible = false,
                    messengerUsername = null,
                    messengerVisible = false,
                )

            assertFalse(
                tx.transactional {
                    repository.updateContactInfo(userId = -1, contactInfo = contactInfo, expectedVersion = 1L)
                },
            )
            assertEquals(before, tx.transactional { repository.findUserById(1) })
        }
    }

    @Test
    fun `user creation atomically ignores a duplicate email and keeps the original row`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val first =
                tx.transactional {
                    repository.createUser(
                        email = "duplicate@example.com",
                        password = "first-hash",
                        name = "First",
                        role = UserRole.BUYER,
                    )
                }
            val duplicate =
                tx.transactional {
                    repository.createUser(
                        email = "duplicate@example.com",
                        password = "second-hash",
                        name = "Second",
                        role = UserRole.VENDOR,
                    )
                }

            assertNotNull(first)
            assertNull(duplicate)
            assertEquals("First", tx.transactional { repository.findUser("duplicate@example.com")?.name })
        }
    }

    @Test
    fun `user lookups distinguish missing rows and creation preserves optional profile data`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()

            tx.transactional {
                assertEquals("test-user-1@example.com", repository.findUser("test-user-1@example.com")?.email)
                assertEquals(1L, repository.findUserById(1)?.id)
                assertNull(repository.findUser("missing@example.com"))
                assertNull(repository.findUserById(-1))

                val created =
                    assertNotNull(
                        repository.createUser(
                            email = "vendor@example.com",
                            password = "hashed-password",
                            name = "Vendor",
                            role = UserRole.VENDOR,
                            phoneNumber = "+3612345678",
                            whatsappNumber = "+3612345679",
                            viberNumber = "+3612345680",
                            messengerUsername = "vendor.chat",
                        ),
                        "the first insert for an unused email must succeed",
                    )

                assertEquals("vendor@example.com", created.email)
                assertEquals("hashed-password", created.passwordHash)
                assertEquals(UserRole.VENDOR, created.role)
                assertEquals("+3612345678", created.phoneNumber)
                assertEquals("+3612345679", created.whatsappNumber)
                assertEquals("+3612345680", created.viberNumber)
                assertEquals("vendor.chat", created.messengerUsername)
                assertEquals(created, repository.findUserById(created.id))
            }
        }
    }

    @Test
    fun `refresh token validation distinguishes missing expired valid and reused tokens`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()

            tx.transactional {
                val now = repository.currentDatabaseTime()
                val familyExpiresAt = now.plusSeconds(3600)
                repository.saveRefreshToken(
                    userId = 1,
                    token = "fresh-token",
                    familyId = "fresh-family",
                    tokenExpiresAt = familyExpiresAt,
                    familyExpiresAt = familyExpiresAt,
                )

                assertInstantMatchesPostgresPrecision(
                    familyExpiresAt,
                    assertNotNull(
                        repository.activeTokenFamilyExpiresAt(
                            1,
                            "fresh-family",
                            repository.currentDatabaseTime(),
                        ),
                    ),
                )
                val persistedRow =
                    RefreshTokensTable
                        .selectAll()
                        .where { RefreshTokensTable.token eq "fresh-token" }
                        .single()
                assertEquals(familyExpiresAt, persistedRow[RefreshTokensTable.expiresAt])
                assertEquals(familyExpiresAt, persistedRow[RefreshTokensTable.familyExpiresAt])

                val validation =
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "fresh-token")
                val valid = assertIs<TokenValidationResult.Valid>(validation)
                assertEquals("fresh-family", valid.familyId)
                assertInstantMatchesPostgresPrecision(familyExpiresAt, valid.familyExpiresAt)
                assertNull(
                    repository.activeTokenFamilyExpiresAt(
                        1,
                        "fresh-family",
                        repository.currentDatabaseTime(),
                    ),
                )
                assertEquals(
                    TokenValidationResult.AlreadyRevoked("fresh-family"),
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "fresh-token"),
                )
                assertEquals(
                    TokenValidationResult.NotFound,
                    repository.validateAndRevokeRefreshToken(userId = 2, token = "fresh-token"),
                )
                assertEquals(
                    TokenValidationResult.NotFound,
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "missing-token"),
                )

                val expiredAt = repository.currentDatabaseTime().minusSeconds(1)
                repository.saveRefreshToken(
                    userId = 1,
                    token = "expired-token",
                    familyId = "expired-family",
                    tokenExpiresAt = expiredAt,
                    familyExpiresAt = expiredAt.plusSeconds(60),
                )
                assertEquals(
                    TokenValidationResult.NotFound,
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "expired-token"),
                )
            }
        }
    }

    @Test
    fun `refresh token cannot expire after its family`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            tx.transactional {
                val now = repository.currentDatabaseTime()
                assertFailsWith<IllegalArgumentException> {
                    repository.saveRefreshToken(
                        userId = 1,
                        token = "outliving-family-token",
                        familyId = "family-expiry-invariant",
                        tokenExpiresAt = now.plusSeconds(120),
                        familyExpiresAt = now.plusSeconds(60),
                    )
                }
                assertEquals(
                    0L,
                    RefreshTokensTable
                        .selectAll()
                        .where { RefreshTokensTable.token eq "outliving-family-token" }
                        .count(),
                )
            }
        }
    }

    @Test
    fun `refresh token revocation is scoped by family user and token`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()

            tx.transactional {
                val familyExpiresAt = repository.currentDatabaseTime().plusSeconds(3600)
                repository.saveRefreshToken(
                    userId = 1,
                    token = "family-user-one",
                    familyId = "shared-family",
                    tokenExpiresAt = familyExpiresAt,
                    familyExpiresAt = familyExpiresAt,
                )
                repository.saveRefreshToken(
                    userId = 2,
                    token = "family-user-two",
                    familyId = "shared-family",
                    tokenExpiresAt = familyExpiresAt,
                    familyExpiresAt = familyExpiresAt,
                )
                repository.saveRefreshToken(
                    userId = 1,
                    token = "specific-token",
                    familyId = "specific-family",
                    tokenExpiresAt = familyExpiresAt,
                    familyExpiresAt = familyExpiresAt,
                )
                repository.saveRefreshToken(
                    userId = 1,
                    token = "user-token",
                    familyId = "user-family",
                    tokenExpiresAt = familyExpiresAt,
                    familyExpiresAt = familyExpiresAt,
                )
                val otherFamilyExpiresAt = familyExpiresAt
                repository.saveRefreshToken(
                    userId = 2,
                    token = "unrelated-user-token",
                    familyId = "other-family",
                    tokenExpiresAt = otherFamilyExpiresAt,
                    familyExpiresAt = otherFamilyExpiresAt,
                )

                repository.revokeTokenFamily("shared-family")
                repository.revokeSpecificRefreshToken(userId = 1, token = "specific-token")
                repository.revokeAllTokensForUser(userId = 1)

                assertEquals(
                    TokenValidationResult.AlreadyRevoked("shared-family"),
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "family-user-one"),
                )
                assertEquals(
                    TokenValidationResult.AlreadyRevoked("shared-family"),
                    repository.validateAndRevokeRefreshToken(userId = 2, token = "family-user-two"),
                )
                assertEquals(
                    TokenValidationResult.AlreadyRevoked("specific-family"),
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "specific-token"),
                )
                assertEquals(
                    TokenValidationResult.AlreadyRevoked("user-family"),
                    repository.validateAndRevokeRefreshToken(userId = 1, token = "user-token"),
                )
                val validation =
                    repository.validateAndRevokeRefreshToken(userId = 2, token = "unrelated-user-token")
                val valid = assertIs<TokenValidationResult.Valid>(validation)
                assertEquals("other-family", valid.familyId)
                assertInstantMatchesPostgresPrecision(otherFamilyExpiresAt, valid.familyExpiresAt)
            }
        }
    }

    @Test
    fun `concurrent verification and reset token claims each have exactly one winner`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val (verificationId, resetId) =
                tx.transactional {
                    repository.createVerificationToken(1, "verification-claim-race", Instant.now().plusSeconds(3600))
                    repository.createPasswordResetToken(1, "reset-claim-race", Instant.now().plusSeconds(3600))
                    repository.findVerificationToken("verification-claim-race")!!.id to
                        repository.findPasswordResetToken("reset-claim-race")!!.id
                }

            val verificationResults =
                concurrentClaims {
                    tx.transactional { repository.markTokenUsed(verificationId) }
                }
            val resetResults =
                concurrentClaims {
                    tx.transactional { repository.markPasswordResetTokenUsed(resetId, Instant.now()) }
                }

            assertEquals(1, verificationResults.count { it })
            assertEquals(1, verificationResults.count { !it })
            assertEquals(1, resetResults.count { it })
            assertEquals(1, resetResults.count { !it })
        }
    }

    @Test
    fun `failed login updates increment attempts and reset both lock fields`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val lockUntil = Instant.parse("2030-01-01T00:00:00Z")

            tx.transactional { repository.recordFailedLogin(userId = 1, lockUntil = lockUntil) }
            assertEquals(lockUntil, tx.transactional { repository.findUserById(1)?.lockedUntil })

            tx.transactional { repository.recordFailedLogin(userId = 1, lockUntil = null) }
            val failed = assertNotNull(tx.transactional { repository.findUserById(1) })
            assertEquals(2, failed.failedLoginAttempts)
            assertNull(failed.lockedUntil)

            tx.transactional { repository.resetFailedLogins(userId = 1) }
            val reset = assertNotNull(tx.transactional { repository.findUserById(1) })
            assertEquals(0, reset.failedLoginAttempts)
            assertNull(reset.lockedUntil)
        }
    }

    @Test
    fun `findUserByEmailForUpdate locks case-insensitively and updateLoginFailureState persists explicit state`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val lockUntil = Instant.parse("2030-01-01T00:00:00Z")

            tx.transactional {
                assertNull(repository.findUserByEmailForUpdate("missing@example.com"))
                repository.updateLoginFailureState(userId = 1, failedAttempts = 4, lockedUntil = null)
                val updated = assertNotNull(repository.findUserById(1))
                assertEquals(4, updated.failedLoginAttempts)
                assertNull(updated.lockedUntil)
            }

            val tx1Locked = CompletableDeferred<Unit>()
            val tx2Started = CompletableDeferred<Unit>()
            val releaseTx1 = CompletableDeferred<Unit>()
            val tx2ReadAttempts =
                coroutineScope {
                    val tx1 =
                        async(Dispatchers.IO) {
                            tx.transactional {
                                val user = assertNotNull(repository.findUserByEmailForUpdate("TEST-USER-1@EXAMPLE.COM"))
                                assertEquals("test-user-1@example.com", user.email)
                                tx1Locked.complete(Unit)
                                withTimeout(10_000) { releaseTx1.await() }
                                repository.updateLoginFailureState(
                                    userId = user.id,
                                    failedAttempts = 5,
                                    lockedUntil = lockUntil,
                                )
                            }
                        }
                    val tx2 =
                        async(Dispatchers.IO) {
                            tx1Locked.await()
                            tx2Started.complete(Unit)
                            tx.transactional {
                                assertNotNull(repository.findUserByEmailForUpdate("Test-User-1@example.com"))
                            }
                        }
                    try {
                        tx2Started.await()
                        delay(50)
                        assertFalse(tx2.isCompleted, "tx2 must block on the row lock held by tx1")
                    } finally {
                        releaseTx1.complete(Unit)
                    }
                    tx1.await()
                    tx2.await()
                }

            assertEquals(5, tx2ReadAttempts.failedLoginAttempts)
            assertEquals(lockUntil, tx2ReadAttempts.lockedUntil)
        }
    }

    @Test
    fun `verification tokens can be found consumed invalidated and linked to email verification`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val expiresAt = Instant.parse("2030-01-01T00:00:00Z")

            tx.transactional {
                repository.createVerificationToken(userId = 1, token = "verify-one", expiresAt = expiresAt)
                repository.createVerificationToken(userId = 1, token = "verify-two", expiresAt = expiresAt)

                val token = assertNotNull(repository.findVerificationToken("verify-one"))
                assertEquals(1L, token.userId)
                assertEquals(expiresAt, token.expiresAt)
                assertFalse(token.used)
                assertNull(repository.findVerificationToken("missing-verification-token"))

                assertTrue(repository.markTokenUsed(token.id))
                assertFalse(repository.markTokenUsed(token.id))
                assertFalse(repository.markTokenUsed(-1))
            }

            tx.transactional { repository.invalidateVerificationTokens(userId = 1) }
            assertTrue(assertNotNull(tx.transactional { repository.findVerificationToken("verify-two") }).used)

            val beforeVerify = assertNotNull(tx.transactional { repository.findUserById(1) })
            assertEquals(1L, beforeVerify.version)

            tx.transactional { repository.markEmailVerified(userId = 1) }
            val afterVerify = assertNotNull(tx.transactional { repository.findUserById(1) })
            assertTrue(afterVerify.isEmailVerified)
            assertEquals(2L, afterVerify.version)
        }
    }

    @Test
    fun `password reset token lifecycle and account updates persist nulls and visibility flags`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val expiresAt = Instant.parse("2030-01-01T00:00:00Z")
            val usedAt = Instant.parse("2026-01-02T03:04:05Z")
            val contactInfo =
                UserContactInfo(
                    phoneNumber = "+3612345678",
                    phoneNumberVisible = true,
                    whatsappNumber = "+3612345679",
                    whatsappVisible = false,
                    viberNumber = null,
                    viberVisible = false,
                    messengerUsername = "vendor.chat",
                    messengerVisible = true,
                )

            val tokenId =
                tx.transactional {
                    repository.createPasswordResetToken(userId = 1, token = "reset-one", expiresAt = expiresAt)
                    repository.createPasswordResetToken(userId = 1, token = "reset-two", expiresAt = expiresAt)

                    val token = assertNotNull(repository.findPasswordResetToken("reset-one"))
                    assertEquals(1L, token.userId)
                    assertEquals(expiresAt, token.expiresAt)
                    assertFalse(token.used)
                    assertNull(token.usedAt)
                    assertTrue(token.createdAt <= repository.currentDatabaseTime())
                    assertNull(repository.findPasswordResetToken("missing-reset-token"))

                    token.id
                }

            assertTrue(tx.transactional { repository.markPasswordResetTokenUsed(tokenId, usedAt) })
            assertFalse(tx.transactional { repository.markPasswordResetTokenUsed(tokenId, usedAt.plusSeconds(1)) })
            assertFalse(tx.transactional { repository.markPasswordResetTokenUsed(-1, usedAt) })
            assertEquals(usedAt, tx.transactional { repository.findPasswordResetToken("reset-one")?.usedAt })

            tx.transactional { repository.invalidatePasswordResetTokens(userId = 1) }
            val invalidated = assertNotNull(tx.transactional { repository.findPasswordResetToken("reset-two") })
            assertTrue(invalidated.used)
            assertNull(invalidated.usedAt)

            tx.transactional {
                repository.updatePassword(userId = 1, newPasswordHash = "new-hashed-password")
                assertTrue(
                    repository.updateContactInfo(userId = 1, contactInfo = contactInfo, expectedVersion = 1L),
                )
            }

            val user = assertNotNull(tx.transactional { repository.findUserById(1) })
            assertEquals(2L, user.version)
            assertEquals("new-hashed-password", user.passwordHash)
            assertEquals(contactInfo.phoneNumber, user.phoneNumber)
            assertEquals(contactInfo.phoneNumberVisible, user.phoneNumberVisible)
            assertEquals(contactInfo.whatsappNumber, user.whatsappNumber)
            assertEquals(contactInfo.whatsappVisible, user.whatsappVisible)
            assertEquals(contactInfo.viberNumber, user.viberNumber)
            assertEquals(contactInfo.viberVisible, user.viberVisible)
            assertEquals(contactInfo.messengerUsername, user.messengerUsername)
            assertEquals(contactInfo.messengerVisible, user.messengerVisible)

            assertFalse(
                tx.transactional {
                    repository.updateContactInfo(
                        userId = 1,
                        contactInfo = contactInfo.copy(phoneNumber = null),
                        expectedVersion = 1L,
                    )
                },
            )
            assertEquals(contactInfo.phoneNumber, tx.transactional { repository.findUserById(1)?.phoneNumber })
            assertTrue(
                tx.transactional {
                    repository.updateContactInfo(
                        userId = 1,
                        contactInfo = contactInfo.copy(phoneNumber = null),
                        expectedVersion = 2L,
                    )
                },
            )
            val afterThirdUpdate = assertNotNull(tx.transactional { repository.findUserById(1) })
            assertEquals(3L, afterThirdUpdate.version)
            assertNull(afterThirdUpdate.phoneNumber)
        }
    }

    @Test
    fun `candidate token hash lookups resolve tokens persisted under rotated previous HMAC keys`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val activeRefreshHash = "active-refresh-hash"
            val previousRefreshHash = "previous-refresh-hash"
            val previousVerifyHash = "previous-verify-hash"
            val previousResetHash = "previous-reset-hash"

            tx.transactional {
                repository.saveRefreshToken(
                    userId = 1,
                    token = previousRefreshHash,
                    familyId = "rotated-family",
                    tokenExpiresAt = now.plusSeconds(300),
                    familyExpiresAt = now.plusSeconds(600),
                )
                repository.createVerificationToken(1, previousVerifyHash, now.plusSeconds(300))
                repository.createPasswordResetToken(1, previousResetHash, now.plusSeconds(300))
            }

            val refreshResult =
                tx.transactional {
                    repository.validateAndRevokeRefreshToken(1, listOf(activeRefreshHash, previousRefreshHash))
                }
            val valid = assertIs<TokenValidationResult.Valid>(refreshResult)
            assertEquals("rotated-family", valid.familyId)

            val verifyRecord =
                tx.transactional {
                    repository.findVerificationToken(listOf("active-verify-hash", previousVerifyHash))
                }
            assertEquals(previousVerifyHash, assertNotNull(verifyRecord).token)

            val resetRecord =
                tx.transactional {
                    repository.findPasswordResetToken(listOf("active-reset-hash", previousResetHash))
                }
            assertEquals(previousResetHash, assertNotNull(resetRecord).token)
        }
    }

    @Test
    fun `findContactInfosByIds uses narrow projection and short-circuits empty input in PostgreSQL`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val (emptyMapResult, emptySql) =
                captureExecutedSql {
                    tx.transactional { repository.findContactInfosByIds(emptyList()) }
                }
            assertEquals(emptyMap(), emptyMapResult)
            assertEquals(0, emptySql.size)

            val createdIds =
                tx.transactional {
                    val visibleUser =
                        assertNotNull(
                            repository.createUser(
                                email = "batch-visible-${UUID.randomUUID()}@example.com",
                                password = UUID.randomUUID().toString(),
                                name = "Visible Driver",
                                role = UserRole.VENDOR,
                                phoneNumber = "+36301112233",
                            ),
                        )
                    repository.updateContactInfo(
                        userId = visibleUser.id,
                        contactInfo =
                            UserContactInfo(
                                phoneNumber = "+36301112233",
                                phoneNumberVisible = true,
                                whatsappNumber = "+36301112244",
                                whatsappVisible = false,
                                viberNumber = null,
                                viberVisible = true,
                                messengerUsername = "visible.driver",
                                messengerVisible = true,
                            ),
                        expectedVersion = visibleUser.version,
                    )
                    listOf(visibleUser.id, 1L, 999_999L)
                }

            val (contacts, capturedSql) =
                tx.transactional {
                    captureExecutedSql { repository.findContactInfosByIds(createdIds) }
                }

            assertEquals(1, capturedSql.size)
            val normalizedSql = capturedSql.single().lowercase(Locale.ROOT)
            assertFalse("password_hash" in normalizedSql, "Query must not project password_hash: $normalizedSql")
            assertFalse("email" in normalizedSql, "Query must not project email: $normalizedSql")
            assertEquals(setOf(createdIds[0], 1L), contacts.keys)
            val visibleContact = assertNotNull(contacts[createdIds[0]])
            assertEquals("Visible Driver", visibleContact.displayName)
            assertEquals("+36301112233", visibleContact.phoneNumber)
            assertNull(visibleContact.whatsappNumber)
            assertEquals("visible.driver", visibleContact.messengerUsername)
        }
    }

    @Test
    fun `refresh_tokens rotation linkage enforces check constraint and clears rotated_to_token_id on purge`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = UserRepositoryI()
            val now = Instant.parse("2030-01-01T00:00:00Z")
            val familyExpiry = now.plusSeconds(3600)

            val (firstId, secondId) =
                tx.transactional {
                    val first =
                        repository.saveRefreshToken(
                            userId = 1L,
                            token = "rot-${UUID.randomUUID()}",
                            familyId = "rot-family",
                            tokenExpiresAt = familyExpiry,
                            familyExpiresAt = familyExpiry,
                        )
                    val second =
                        repository.saveRefreshToken(
                            userId = 1L,
                            token = "rot-${UUID.randomUUID()}",
                            familyId = "rot-family",
                            tokenExpiresAt = familyExpiry,
                            familyExpiresAt = familyExpiry,
                        )
                    first to second
                }

            assertFailsWith<Exception> {
                tx.transactional {
                    RefreshTokensTable.insert {
                        it[userId] = 1L
                        it[token] = "bad-${UUID.randomUUID()}"
                        it[familyId] = "bad-family"
                        it[createdAt] = now
                        it[expiresAt] = familyExpiry
                        it[familyExpiresAt] = familyExpiry
                        it[rotatedAt] = null
                        it[rotatedToTokenId] = secondId
                    }
                }
            }

            tx.transactional {
                repository.markRefreshTokenRotated(
                    tokenId = firstId,
                    rotatedToTokenId = secondId,
                    rotatedAt = now,
                )
                assertTrue(repository.isRefreshTokenActive(secondId, now.plusSeconds(1)))
                RefreshTokensTable.deleteWhere { RefreshTokensTable.id eq secondId }
                assertFalse(repository.isRefreshTokenActive(secondId, now.plusSeconds(1)))

                val updatedPredecessor =
                    RefreshTokensTable
                        .selectAll()
                        .where { RefreshTokensTable.id eq firstId }
                        .single()
                assertNotNull(updatedPredecessor[RefreshTokensTable.rotatedAt])
                assertNull(updatedPredecessor[RefreshTokensTable.rotatedToTokenId])
            }
        }
    }

    private suspend fun concurrentClaims(action: suspend () -> Boolean): List<Boolean> {
        val start = CyclicBarrier(2)
        return coroutineScope {
            listOf(
                async(Dispatchers.IO) {
                    start.await(10, TimeUnit.SECONDS)
                    action()
                },
                async(Dispatchers.IO) {
                    start.await(10, TimeUnit.SECONDS)
                    action()
                },
            ).map { it.await() }
        }
    }
}
