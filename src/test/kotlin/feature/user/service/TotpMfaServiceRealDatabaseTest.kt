/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.audit.ExposedSecurityAuditLog
import com.mozgobolt.core.data.audit.database.SecurityAuditLogTable
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.security.TotpGeneratorVerifier
import com.mozgobolt.core.data.security.TotpSecretCipherI
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.user.data.database.UserMfaRecoveryCodesTable
import com.mozgobolt.feature.user.data.repository.UserMfaRepositoryI
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.UserRole
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class TotpMfaServiceRealDatabaseTest {
    private val secureRandom = SecureRandom()
    private val passwordService =
        object : PasswordService {
            override suspend fun hashPassword(password: String): String = "hashed:$password"

            override suspend fun verifyPassword(
                password: String,
                hash: String,
            ): Boolean = hash == hashPassword(password)
        }

    private fun newKeyMaterial(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(secureRandom::nextBytes))

    @Test
    fun `setup, confirm, monotonic TOTP replay rejection, single-use recovery code, and disable work end-to-end`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val mfaRepository = UserMfaRepositoryI()
            val totp = TotpGeneratorVerifier(secureRandom)
            val cipher = TotpSecretCipherI(newKeyMaterial())
            val oldHashKey = UUID.randomUUID().toString()
            val tokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = "mozgobolt-test",
                    issuer = "mozgobolt-test",
                    tokenHashKey = oldHashKey,
                )
            val auditLog = ExposedSecurityAuditLog()
            val mfaService =
                TotpMfaServiceI(
                    userRepository = userRepository,
                    userMfaRepository = mfaRepository,
                    passwordService = passwordService,
                    tokenManager = tokenManager,
                    totpGeneratorVerifier = totp,
                    totpSecretCipher = cipher,
                    tx = tx,
                    auditLog = auditLog,
                )
            val password = "Pass-${UUID.randomUUID()}"
            val (userId, refreshTokenId) =
                tx.transactional {
                    val user =
                        checkNotNull(
                            userRepository.createUser(
                                email = "mfa-real-db@example.test",
                                password = passwordService.hashPassword(password),
                                name = "MFA Real DB User",
                                role = UserRole.VENDOR,
                            ),
                        )
                    val dbNow = userRepository.currentDatabaseTime()
                    val tokenId =
                        userRepository.saveRefreshToken(
                            userId = user.id,
                            token = tokenManager.hashTokenForStorage(UUID.randomUUID().toString()),
                            familyId = UUID.randomUUID().toString(),
                            tokenExpiresAt = dbNow.plusSeconds(3600),
                            familyExpiresAt = dbNow.plusSeconds(3600),
                        )
                    user.id to tokenId
                }

            val setup =
                mfaService.setupTotp(userId = userId, currentPassword = password).fold(
                    onSuccess = { it },
                    onError = { fail("setup failed: $it") },
                )
            assertTrue(setup.otpauthUri.startsWith("otpauth://totp/MozgoBolt:mfa-real-db%40example.test"))
            val stagedRecord = checkNotNull(tx.transactional { mfaRepository.findMfaRecord(userId) })
            assertFalse(stagedRecord.isTotpEnabled)
            assertNotNull(stagedRecord.totpPendingSecretEncrypted)

            val dbNowForConfirm = tx.transactional { userRepository.currentDatabaseTime() }
            val confirmCode = totp.generateCode(setup.secret, dbNowForConfirm)
            val wrongCode = if (confirmCode == "000000") "000001" else "000000"
            mfaService.confirmTotp(userId = userId, totpCode = wrongCode).fold(
                onSuccess = { fail("expected wrong TOTP code to fail") },
                onError = { assertEquals(MfaError.INVALID_MFA_CODE, it) },
            )

            val confirmed =
                mfaService.confirmTotp(userId = userId, totpCode = confirmCode).fold(
                    onSuccess = { it },
                    onError = { fail("confirm failed: $it") },
                )
            assertEquals(8, confirmed.recoveryCodes.size)

            val activeRecord = checkNotNull(tx.transactional { mfaRepository.findMfaRecord(userId) })
            assertTrue(activeRecord.isTotpEnabled)
            assertNull(activeRecord.totpPendingSecretEncrypted)
            assertNotNull(activeRecord.lastUsedTotpStep)

            val refreshStillActive =
                tx.transactional {
                    userRepository.isRefreshTokenActive(refreshTokenId, userRepository.currentDatabaseTime())
                }
            assertTrue(refreshStillActive, "Enabling MFA must leave existing sessions active")

            // Monotonic TOTP replay rejection on the same step, followed by acceptance on the next step.
            val replayResult =
                tx.transactional {
                    checkNotNull(userRepository.findUserByIdForUpdate(userId))
                    mfaService.verifySecondFactorInActiveTx(
                        userId = userId,
                        totpCode = confirmCode,
                        recoveryCode = null,
                        databaseNow = dbNowForConfirm,
                    )
                }
            assertIs<SecondFactorVerificationResult.InvalidCode>(replayResult)

            val nextStepInstant = dbNowForConfirm.plusSeconds(30)
            val nextStepCode = totp.generateCode(setup.secret, nextStepInstant)
            val nextStepResult =
                tx.transactional {
                    checkNotNull(userRepository.findUserByIdForUpdate(userId))
                    mfaService.verifySecondFactorInActiveTx(
                        userId = userId,
                        totpCode = nextStepCode,
                        recoveryCode = null,
                        databaseNow = nextStepInstant,
                    )
                }
            assertIs<SecondFactorVerificationResult.VerifiedTotp>(nextStepResult)

            // Key rotation support + single-use recovery code consumption.
            val rotatedTokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = "mozgobolt-test",
                    issuer = "mozgobolt-test",
                    tokenHashKey = UUID.randomUUID().toString(),
                    previousTokenHashKeys = listOf(oldHashKey),
                )
            val rotatedMfaService =
                TotpMfaServiceI(
                    userRepository = userRepository,
                    userMfaRepository = mfaRepository,
                    passwordService = passwordService,
                    tokenManager = rotatedTokenManager,
                    totpGeneratorVerifier = totp,
                    totpSecretCipher = cipher,
                    tx = tx,
                    auditLog = auditLog,
                )
            val formattedRecoveryCode = "  ${confirmed.recoveryCodes[0].lowercase(Locale.ROOT)}  "
            val firstUse =
                tx.transactional {
                    checkNotNull(userRepository.findUserByIdForUpdate(userId))
                    rotatedMfaService.verifySecondFactorInActiveTx(
                        userId = userId,
                        totpCode = null,
                        recoveryCode = formattedRecoveryCode,
                        databaseNow = nextStepInstant,
                    )
                }
            assertIs<SecondFactorVerificationResult.VerifiedRecoveryCode>(firstUse)

            val secondUse =
                tx.transactional {
                    checkNotNull(userRepository.findUserByIdForUpdate(userId))
                    rotatedMfaService.verifySecondFactorInActiveTx(
                        userId = userId,
                        totpCode = null,
                        recoveryCode = confirmed.recoveryCodes[0],
                        databaseNow = nextStepInstant,
                    )
                }
            assertIs<SecondFactorVerificationResult.InvalidCode>(secondUse)

            // Disable with a remaining unused recovery code clears all 4 columns and deletes recovery codes.
            mfaService
                .disableTotp(
                    userId = userId,
                    currentPassword = password,
                    totpCode = null,
                    recoveryCode = confirmed.recoveryCodes[1],
                ).fold(
                    onSuccess = {},
                    onError = { fail("disable failed: $it") },
                )

            val disabledRecord = checkNotNull(tx.transactional { mfaRepository.findMfaRecord(userId) })
            assertFalse(disabledRecord.isTotpEnabled)
            assertNull(disabledRecord.totpSecretEncrypted)
            assertNull(disabledRecord.totpPendingSecretEncrypted)
            assertNull(disabledRecord.totpEnabledAt)
            assertNull(disabledRecord.lastUsedTotpStep)

            val remainingRecoveryRows =
                tx.transactional {
                    UserMfaRecoveryCodesTable
                        .selectAll()
                        .where { UserMfaRecoveryCodesTable.userId eq userId }
                        .count()
                }
            assertEquals(0L, remainingRecoveryRows)

            val auditEvents =
                tx.transactional {
                    SecurityAuditLogTable
                        .selectAll()
                        .where { SecurityAuditLogTable.actorUserId eq userId }
                        .orderBy(SecurityAuditLogTable.id to SortOrder.ASC)
                        .map { row -> row[SecurityAuditLogTable.eventType] to row[SecurityAuditLogTable.outcome] }
                }
            // Login second-factor audit rows are emitted by UserLoginOperationsI (not verifySecondFactorInActiveTx).
            assertEquals(
                listOf(
                    SecurityAuditEventType.MFA_SETUP_STARTED to SecurityAuditOutcome.SUCCEEDED,
                    SecurityAuditEventType.MFA_VERIFICATION_FAILED to SecurityAuditOutcome.FAILED,
                    SecurityAuditEventType.MFA_ENABLED to SecurityAuditOutcome.SUCCEEDED,
                    SecurityAuditEventType.MFA_DISABLED to SecurityAuditOutcome.SUCCEEDED,
                ),
                auditEvents,
            )
        }
    }

    @Test
    fun `deleting a user cascades and removes all stored MFA recovery codes`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val mfaRepository = UserMfaRepositoryI()
            val totp = TotpGeneratorVerifier(secureRandom)
            val cipher = TotpSecretCipherI(newKeyMaterial())
            val tokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = "mozgobolt-test",
                    issuer = "mozgobolt-test",
                    tokenHashKey = UUID.randomUUID().toString(),
                )
            val mfaService =
                TotpMfaServiceI(
                    userRepository = userRepository,
                    userMfaRepository = mfaRepository,
                    passwordService = passwordService,
                    tokenManager = tokenManager,
                    totpGeneratorVerifier = totp,
                    totpSecretCipher = cipher,
                    tx = tx,
                    auditLog = NoOpSecurityAuditLog,
                )
            val password = "Pass-${UUID.randomUUID()}"
            val userId =
                tx.transactional {
                    checkNotNull(
                        userRepository.createUser(
                            email = "mfa-cascade-delete@example.test",
                            password = passwordService.hashPassword(password),
                            name = "MFA Cascade User",
                            role = UserRole.BUYER,
                        ),
                    ).id
                }

            val setup =
                mfaService.setupTotp(userId = userId, currentPassword = password).fold(
                    onSuccess = { it },
                    onError = { fail("setup failed: $it") },
                )
            val confirmInstant = tx.transactional { userRepository.currentDatabaseTime() }
            val confirmCode = totp.generateCode(setup.secret, confirmInstant)
            mfaService.confirmTotp(userId = userId, totpCode = confirmCode).fold(
                onSuccess = {},
                onError = { fail("confirm failed: $it") },
            )

            assertEquals(
                8L,
                tx.transactional {
                    UserMfaRecoveryCodesTable
                        .selectAll()
                        .where { UserMfaRecoveryCodesTable.userId eq userId }
                        .count()
                },
            )

            val deleted =
                tx.transactional {
                    setSystemRlsScopeInCurrentTransaction()
                    userRepository.deleteUser(userId)
                }
            assertTrue(deleted)
            assertEquals(
                0L,
                tx.transactional {
                    UserMfaRecoveryCodesTable
                        .selectAll()
                        .where { UserMfaRecoveryCodesTable.userId eq userId }
                        .count()
                },
            )
        }
    }
}
