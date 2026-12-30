/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.audit.ExposedSecurityAuditLog
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.SessionRevocationError
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.UserRole
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActiveSessionsRealDatabaseTest {
    private val passwordService =
        object : PasswordService {
            override suspend fun hashPassword(password: String): String = "hashed:$password"

            override suspend fun verifyPassword(
                password: String,
                hash: String,
            ): Boolean = hash == hashPassword(password)
        }

    @Test
    fun `listActiveSessions aggregates family history and revokeSession blocks cross-user BOLA`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val revocationBus = SessionRevocationBus()
            val tokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    issuer = "mozgobolt-test",
                    audience = "mozgobolt-test",
                )
            val sessionService =
                testUserSessionService(
                    userRepository = userRepository,
                    passwordService = passwordService,
                    vehicleAssignmentSessionTerminator = FakeVehicleAssignmentSessionTerminator(),
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = FakeSyncService(),
                    tx = tx,
                    revocationBus = revocationBus,
                    auditLog = ExposedSecurityAuditLog(),
                    tokenManager = tokenManager,
                )

            val familyCurrent = UUID.randomUUID().toString()
            val familyOther = UUID.randomUUID().toString()
            val familyVictim = UUID.randomUUID().toString()
            val dpopJkt =
                Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
            val currentRawToken = "rt-${UUID.randomUUID()}"
            val otherRawToken = "rt-${UUID.randomUUID()}"
            val victimRawToken = "rt-${UUID.randomUUID()}"
            val currentTokenHash = tokenManager.hashTokenForStorage(currentRawToken)
            val otherTokenHash = tokenManager.hashTokenForStorage(otherRawToken)
            val victimTokenHash = tokenManager.hashTokenForStorage(victimRawToken)

            val (userAId, userBId) =
                tx.transactional {
                    val userA =
                        checkNotNull(
                            userRepository.createUser(
                                email = "sessions-a-${UUID.randomUUID()}@example.test",
                                password = passwordService.hashPassword("Pass-${UUID.randomUUID()}"),
                                name = "Session Owner A",
                                role = UserRole.BUYER,
                            ),
                        )
                    val userB =
                        checkNotNull(
                            userRepository.createUser(
                                email = "sessions-b-${UUID.randomUUID()}@example.test",
                                password = passwordService.hashPassword("Pass-${UUID.randomUUID()}"),
                                name = "Session Owner B",
                                role = UserRole.BUYER,
                            ),
                        )
                    val now = userRepository.currentDatabaseTime()
                    userRepository.saveRefreshToken(
                        userId = userA.id,
                        token = currentTokenHash,
                        familyId = familyCurrent,
                        tokenExpiresAt = now.plusSeconds(3_600),
                        familyExpiresAt = now.plusSeconds(7_200),
                        dpopJkt = dpopJkt,
                        userAgentSummary = "Chrome on macOS",
                        lastUsedAt = now,
                    )
                    userRepository.saveRefreshToken(
                        userId = userA.id,
                        token = otherTokenHash,
                        familyId = familyOther,
                        tokenExpiresAt = now.plusSeconds(3_600),
                        familyExpiresAt = now.plusSeconds(7_200),
                        dpopJkt = dpopJkt,
                        userAgentSummary = "MozgoBolt App on Android",
                        lastUsedAt = now.minusSeconds(60),
                    )
                    userRepository.saveRefreshToken(
                        userId = userB.id,
                        token = victimTokenHash,
                        familyId = familyVictim,
                        tokenExpiresAt = now.plusSeconds(3_600),
                        familyExpiresAt = now.plusSeconds(7_200),
                        dpopJkt = null,
                        userAgentSummary = "Safari on iOS",
                        lastUsedAt = now,
                    )
                    userA.id to userB.id
                }

            val sessions = sessionService.listActiveSessions(userId = userAId, currentFamilyId = familyCurrent)
            assertEquals(2, sessions.size)
            assertEquals(familyCurrent, sessions[0].familyId)
            assertTrue(sessions[0].isCurrent)
            assertTrue(sessions[0].isDpopBound)
            assertEquals("Chrome on macOS", sessions[0].userAgentSummary)
            assertEquals(familyOther, sessions[1].familyId)
            assertFalse(sessions[1].isCurrent)

            // DPoP mismatch on real PostgreSQL returns DpopMismatch without revoking the token.
            val dpopMismatch =
                tx.transactional {
                    userRepository.validateAndRevokeRefreshToken(
                        userId = userAId,
                        candidateTokenHashes = listOf(otherTokenHash),
                        callerDpopJkt = "wrong-jkt",
                    )
                }
            assertIs<TokenValidationResult.DpopMismatch>(dpopMismatch)

            // Cross-user BOLA: User A cannot revoke User B's session.
            val crossUserAttempt = sessionService.revokeSession(userId = userAId, familyId = familyVictim)
            assertEquals(AppResult.Error(SessionRevocationError.SESSION_NOT_FOUND), crossUserAttempt)

            // Victim's session remains active.
            val victimSessions = sessionService.listActiveSessions(userId = userBId, currentFamilyId = familyVictim)
            assertEquals(1, victimSessions.size)

            // Owner revokes own other session; repeat returns SESSION_NOT_FOUND.
            val firstRevoke = sessionService.revokeSession(userId = userAId, familyId = familyOther)
            assertEquals(AppResult.Success(Unit), firstRevoke)
            assertEquals(
                AppResult.Error(SessionRevocationError.SESSION_NOT_FOUND),
                sessionService.revokeSession(userId = userAId, familyId = familyOther),
            )

            // Refresh-token family resolution distinguishes active/revoked families and rejects cross-user tokens.
            assertEquals(familyCurrent, sessionService.findRefreshTokenFamilyId(userAId, currentRawToken))
            assertEquals(familyOther, sessionService.findRefreshTokenFamilyId(userAId, otherRawToken))
            assertNull(sessionService.findRefreshTokenFamilyId(userAId, victimRawToken))
            assertNull(sessionService.findRefreshTokenFamilyId(userAId, "rt-${UUID.randomUUID()}"))
            assertEquals(familyVictim, sessionService.findRefreshTokenFamilyId(userBId, victimRawToken))
        }
    }
}
