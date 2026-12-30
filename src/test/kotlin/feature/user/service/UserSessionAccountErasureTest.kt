/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.idempotency.userPrincipalScope
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.feature.compliance.domain.ErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.test.runTest
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class UserSessionAccountErasureTest {
    @Test
    fun `userPrincipalScope uses canonical user prefix`() {
        assertEquals("user:42", userPrincipalScope(42L))
    }

    @Test
    fun `deleteAccount erases idempotency keys atomically when user deletion succeeds`() =
        runTest {
            val harness = newHarness()
            val runtimePassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "erase-test@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Test User",
                        role = UserRole.BUYER,
                        phoneNumber = null,
                        whatsappNumber = null,
                        viberNumber = null,
                        messengerUsername = null,
                    ),
                )
            val erasedUserIds = mutableListOf<Long>()
            val erasedPhotoConsentUserIds = mutableListOf<Long>()
            val erasedModerationUserIds = mutableListOf<Long>()
            val sessionService =
                testUserSessionService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    idempotencyEraser = { userId ->
                        erasedUserIds.add(userId)
                    },
                    vehiclePhotoConsentEraser = { userId ->
                        erasedPhotoConsentUserIds.add(userId)
                        1
                    },
                    moderationReportEraser = { userId ->
                        erasedModerationUserIds.add(userId)
                        1
                    },
                )

            val result = sessionService.deleteAccount(created.id, runtimePassword)

            assertIs<AppResult.Success<Unit>>(result)
            assertEquals(listOf(created.id), erasedUserIds)
            assertEquals(listOf(created.id), erasedPhotoConsentUserIds)
            assertEquals(listOf(created.id), erasedModerationUserIds)
        }

    @Test
    fun `deleteAccount does not erase idempotency keys when credentials are invalid`() =
        runTest {
            val harness = newHarness()
            val runtimePassword = UUID.randomUUID().toString()
            val wrongPassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "wrong-pw@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Test User",
                        role = UserRole.BUYER,
                        phoneNumber = null,
                        whatsappNumber = null,
                        viberNumber = null,
                        messengerUsername = null,
                    ),
                )
            val erasedUserIds = mutableListOf<Long>()
            val erasedPhotoConsentUserIds = mutableListOf<Long>()
            val erasedModerationUserIds = mutableListOf<Long>()
            val sessionService =
                testUserSessionService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    idempotencyEraser = { userId ->
                        erasedUserIds.add(userId)
                    },
                    vehiclePhotoConsentEraser = { userId ->
                        erasedPhotoConsentUserIds.add(userId)
                        1
                    },
                    moderationReportEraser = { userId ->
                        erasedModerationUserIds.add(userId)
                        1
                    },
                )

            val result = sessionService.deleteAccount(created.id, wrongPassword)

            assertEquals(AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS), result)
            assertEquals(emptyList(), erasedUserIds)
            assertEquals(emptyList(), erasedPhotoConsentUserIds)
            assertEquals(emptyList(), erasedModerationUserIds)
        }

    @Test
    fun `deleteAccount enforces LockoutPolicy and writes ACCOUNT_DELETED FAILED audit entries`() =
        runTest {
            val harness = newHarness()
            val baseTime = Instant.parse("2026-06-01T12:00:00Z")
            harness.repository.databaseNow = baseTime
            val runtimePassword = UUID.randomUUID().toString()
            val wrongPassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "lockout-delete@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Lockout User",
                        role = UserRole.BUYER,
                    ),
                )
            val auditEntries = mutableListOf<SecurityAuditEntry>()
            val sessionService =
                testUserSessionService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    auditLog =
                        object : SecurityAuditLog {
                            override fun appendInCurrentTransaction(entry: SecurityAuditEntry) {
                                auditEntries.add(entry)
                            }
                        },
                )

            repeat(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK) {
                val failed = sessionService.deleteAccount(created.id, wrongPassword)
                assertEquals(AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS), failed)
            }

            val lockedUser = assertNotNull(harness.repository.findUserById(created.id))
            assertEquals(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK, lockedUser.failedLoginAttempts)
            assertNotNull(lockedUser.lockedUntil)

            val lockedEvenWithValidPassword = sessionService.deleteAccount(created.id, runtimePassword)
            assertEquals(AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS), lockedEvenWithValidPassword)
            assertNotNull(harness.repository.findUserById(created.id), "locked account must not be deleted")

            assertEquals(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 1, auditEntries.size)
            assertEquals(
                listOf(SecurityAuditEventType.ACCOUNT_DELETED),
                auditEntries.map(SecurityAuditEntry::eventType).distinct(),
            )
            assertEquals(
                listOf(SecurityAuditOutcome.FAILED),
                auditEntries.map(SecurityAuditEntry::outcome).distinct(),
            )
            assertEquals("INVALID_CREDENTIALS", auditEntries.first().reasonCode)
            assertEquals("ACCOUNT_LOCKED", auditEntries[LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK - 1].reasonCode)
            assertEquals("ACCOUNT_LOCKED", auditEntries.last().reasonCode)

            harness.repository.databaseNow = baseTime.plusSeconds(120)
            val unlockedResult = sessionService.deleteAccount(created.id, runtimePassword)
            assertIs<AppResult.Success<Unit>>(unlockedResult)
            assertNull(harness.repository.findUserById(created.id))
            assertEquals(SecurityAuditOutcome.SUCCEEDED, auditEntries.last().outcome)
        }

    @Test
    fun `deleteAccount LAST_COMPANY_ADMIN does not wipe a concurrent brute-force lockout`() =
        runTest {
            val harness = newHarness()
            val baseTime = Instant.parse("2026-06-01T12:00:00Z")
            harness.repository.databaseNow = baseTime
            val runtimePassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "last-admin-lockout@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Admin User",
                        role = UserRole.VENDOR,
                    ),
                )
            val concurrentLockExpiry = baseTime.plusSeconds(300)
            val racingPasswordService =
                object : PasswordService {
                    override suspend fun hashPassword(password: String): String =
                        harness.passwordService.hashPassword(password)

                    override suspend fun verifyPassword(
                        password: String,
                        hash: String,
                    ): Boolean {
                        // Simulate a concurrent failed login locking this account during Argon2id.
                        harness.repository.updateLoginFailureState(
                            userId = created.id,
                            failedAttempts = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK,
                            lockedUntil = concurrentLockExpiry,
                        )
                        return harness.passwordService.verifyPassword(password, hash)
                    }
                }
            val lastAdminThrowingRepo =
                object : UserRepository by harness.repository {
                    override suspend fun deleteUser(userId: Long): Boolean =
                        throw PSQLException(
                            ServerErrorMessage("Mlast admin\u0000C23514\u0000nusers_last_company_admin_delete\u0000"),
                        )
                }
            val sessionService =
                testUserSessionService(
                    userRepository = lastAdminThrowingRepo,
                    passwordService = racingPasswordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                )

            // Wait: if concurrent lock happened during verifyPassword, executeAccountDeletion rejects with
            // INVALID_CREDENTIALS before deleteUser. So test both:
            // 1) Concurrent lock triggered AFTER verifyPassword (e.g. during deleteUser failure before catch)
            val racingRepoOnDelete =
                object : UserRepository by harness.repository {
                    override suspend fun deleteUser(userId: Long): Boolean {
                        harness.repository.updateLoginFailureState(
                            userId = userId,
                            failedAttempts = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK,
                            lockedUntil = concurrentLockExpiry,
                        )
                        throw PSQLException(
                            ServerErrorMessage("Mlast admin\u0000C23514\u0000nusers_last_company_admin_delete\u0000"),
                        )
                    }
                }
            val sessionServiceRaceOnDelete =
                testUserSessionService(
                    userRepository = racingRepoOnDelete,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                )

            val result = sessionServiceRaceOnDelete.deleteAccount(created.id, runtimePassword)
            assertEquals(AppResult.Error(AccountDeletionError.LAST_COMPANY_ADMIN), result)
            val afterUser = assertNotNull(harness.repository.findUserById(created.id))
            assertEquals(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK, afterUser.failedLoginAttempts)
            assertEquals(concurrentLockExpiry, afterUser.lockedUntil)

            // Keep reference to sessionService to ensure concurrent verifyPassword-time lock also stays intact:
            val lockedResult = sessionService.deleteAccount(created.id, runtimePassword)
            assertEquals(AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS), lockedResult)
        }

    @Test
    fun `deleteAccount is blocked with LEGAL_HOLD_ACTIVE when held and records erasure tombstone on clean delete`() =
        runTest {
            val harness = newHarness()
            val now = Instant.parse("2026-06-15T10:00:00Z")
            harness.repository.databaseNow = now
            val runtimePassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "held-user@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Held User",
                        role = UserRole.BUYER,
                        phoneNumber = null,
                        whatsappNumber = null,
                        viberNumber = null,
                        messengerUsername = null,
                    ),
                )
            var isHeld = true
            val recordedTombstones = mutableListOf<Pair<Long, Instant>>()
            val sessionService =
                testUserSessionService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    legalHoldChecker =
                        object : LegalHoldChecker {
                            override suspend fun hasActiveHoldForUser(userId: Long): Boolean =
                                isHeld && userId == created.id

                            override suspend fun findActiveHeldUserIds(): Set<Long> =
                                if (isHeld) setOf(created.id) else emptySet()

                            override suspend fun hasAnyActiveHold(): Boolean = isHeld
                        },
                    erasureTombstoneRecorder =
                        ErasureTombstoneRecorder { userId, erasedAt ->
                            recordedTombstones += userId to erasedAt
                        },
                )

            val heldResult = sessionService.deleteAccount(created.id, runtimePassword)
            assertEquals(AppResult.Error(AccountDeletionError.LEGAL_HOLD_ACTIVE), heldResult)
            assertNotNull(harness.repository.findUserById(created.id))
            assertEquals(0, harness.repository.findUserById(created.id)?.failedLoginAttempts)
            assertEquals(emptyList(), recordedTombstones)

            isHeld = false
            val cleanResult = sessionService.deleteAccount(created.id, runtimePassword)
            assertIs<AppResult.Success<Unit>>(cleanResult)
            assertNull(harness.repository.findUserById(created.id))
            assertEquals(listOf(created.id to now), recordedTombstones)
        }
}
