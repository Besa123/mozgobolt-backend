/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.security.TotpGeneratorVerifier
import com.mozgobolt.core.data.security.TotpSecretCipherI
import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.GeneratedRefreshToken
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.feature.user.domain.UserMfaRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.PasswordResetToken
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserMfaRecord
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerificationTokenRecord
import kotlinx.coroutines.runBlocking
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class TotpMfaServiceTest {
    private val secureRandom = SecureRandom()

    private fun newKeyMaterial(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(secureRandom::nextBytes))

    private fun newHarness(): MfaTestHarness {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val password = "Pass-${UUID.randomUUID()}"
        val user =
            User(
                id = 42L,
                email = "mfa-owner@example.test",
                name = "MFA Owner",
                passwordHash = "hash:$password",
                role = UserRole.VENDOR,
            )
        val userRepo = InMemoryUserRepo(user = user, initialNow = now)
        val mfaRepo = InMemoryUserMfaRepo(user.id)
        val tx = TrackingTransactionalRunner()
        val passwordService =
            object : PasswordService {
                var verifyCalls = 0

                override suspend fun hashPassword(password: String): String = "hash:$password"

                override suspend fun verifyPassword(
                    password: String,
                    hash: String,
                ): Boolean {
                    verifyCalls++
                    assertFalse(tx.inTransaction, "Password verification must never hold a DB transaction")
                    return hash == "hash:$password"
                }
            }
        val hashSecret = UUID.randomUUID().toString()
        val tokenManager =
            object : TokenManager {
                override fun generateAccessToken(
                    userId: Long,
                    role: String,
                    familyId: String,
                    issuedAt: Instant,
                ): String = error("unused")

                override fun generateRefreshToken(
                    userId: Long,
                    issuedAt: Instant,
                    familyExpiresAt: Instant?,
                ): GeneratedRefreshToken = error("unused")

                override fun verifyAndGetUserIdFromRefreshToken(token: String): Long? = error("unused")

                override fun hashTokenForStorage(token: String): String = "h:$hashSecret:$token"
            }
        val auditEntries = mutableListOf<SecurityAuditEntry>()
        val auditLog =
            object : SecurityAuditLog {
                override fun appendInCurrentTransaction(entry: SecurityAuditEntry) {
                    auditEntries += entry
                }
            }
        val totp = TotpGeneratorVerifier(secureRandom)
        val cipher = TotpSecretCipherI(newKeyMaterial())
        val service =
            TotpMfaServiceI(
                userRepository = userRepo,
                userMfaRepository = mfaRepo,
                passwordService = passwordService,
                tokenManager = tokenManager,
                totpGeneratorVerifier = totp,
                totpSecretCipher = cipher,
                tx = tx,
                auditLog = auditLog,
            )
        return MfaTestHarness(
            service = service,
            userRepo = userRepo,
            mfaRepo = mfaRepo,
            totp = totp,
            auditEntries = auditEntries,
            validPassword = password,
            passwordVerifyCount = { passwordService.verifyCalls },
        )
    }

    @Test
    fun `setup verifies password outside TX, enforces lockout, and stages pending secret`() =
        runBlocking {
            val h = newHarness()

            repeat(LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK - 1) {
                h.service.setupTotp(userId = 42L, currentPassword = "Wrong-${UUID.randomUUID()}").fold(
                    onSuccess = { fail("expected invalid credentials") },
                    onError = { assertEquals(MfaError.INVALID_CREDENTIALS, it) },
                )
            }
            h.service.setupTotp(userId = 42L, currentPassword = "Wrong-${UUID.randomUUID()}").fold(
                onSuccess = { fail("expected lockout on threshold attempt") },
                onError = { assertEquals(MfaError.ACCOUNT_LOCKED, it) },
            )
            val verifyCountAtLock = h.passwordVerifyCount()

            h.service.setupTotp(userId = 42L, currentPassword = h.validPassword).fold(
                onSuccess = { fail("expected ACCOUNT_LOCKED while lock active") },
                onError = { assertEquals(MfaError.ACCOUNT_LOCKED, it) },
            )
            assertEquals(verifyCountAtLock, h.passwordVerifyCount(), "Locked account must not re-run Argon2id")

            // Advance past lockout expiry; valid password succeeds and resets failedLoginAttempts.
            h.userRepo.now = h.userRepo.now.plusSeconds(120)
            val setup =
                h.service.setupTotp(userId = 42L, currentPassword = h.validPassword).fold(
                    onSuccess = { it },
                    onError = { fail("expected setup to succeed after lock expiry, got $it") },
                )
            assertEquals(0, h.userRepo.user?.failedLoginAttempts)
            assertNull(h.userRepo.user?.lockedUntil)
            assertTrue(setup.otpauthUri.startsWith("otpauth://totp/MozgoBolt:"))
            assertNotNull(h.mfaRepo.record?.totpPendingSecretEncrypted)
            assertFalse(h.mfaRepo.record?.isTotpEnabled == true)
            assertEquals(SecurityAuditEventType.MFA_SETUP_STARTED, h.auditEntries.last().eventType)
            assertEquals(SecurityAuditOutcome.SUCCEEDED, h.auditEntries.last().outcome)
        }

    @Test
    fun `confirm rejects missing setup, invalid code, activates once, and preserves replay protection`() =
        runBlocking {
            val h = newHarness()

            h.service.confirmTotp(userId = 42L, totpCode = "000000").fold(
                onSuccess = { fail("expected MFA_SETUP_NOT_STARTED") },
                onError = { assertEquals(MfaError.MFA_SETUP_NOT_STARTED, it) },
            )

            val setup =
                h.service.setupTotp(42L, h.validPassword).fold(
                    onSuccess = { it },
                    onError = { fail("setup failed: $it") },
                )
            val validCode = h.totp.generateCode(setup.secret, h.userRepo.now)
            val wrongCode = if (validCode == "000000") "000001" else "000000"

            h.service.confirmTotp(42L, wrongCode).fold(
                onSuccess = { fail("expected INVALID_MFA_CODE") },
                onError = { assertEquals(MfaError.INVALID_MFA_CODE, it) },
            )
            assertEquals(SecurityAuditEventType.MFA_VERIFICATION_FAILED, h.auditEntries.last().eventType)

            val confirmed =
                h.service.confirmTotp(42L, validCode).fold(
                    onSuccess = { it },
                    onError = { fail("confirm failed: $it") },
                )
            assertEquals(8, confirmed.recoveryCodes.size)
            assertTrue(h.mfaRepo.record?.isTotpEnabled == true)
            assertNull(h.mfaRepo.record?.totpPendingSecretEncrypted)
            assertEquals(SecurityAuditEventType.MFA_ENABLED, h.auditEntries.last().eventType)

            h.service.setupTotp(42L, h.validPassword).fold(
                onSuccess = { fail("expected MFA_ALREADY_ENABLED on setup") },
                onError = { assertEquals(MfaError.MFA_ALREADY_ENABLED, it) },
            )
            h.service.confirmTotp(42L, validCode).fold(
                onSuccess = { fail("expected MFA_ALREADY_ENABLED on confirm") },
                onError = { assertEquals(MfaError.MFA_ALREADY_ENABLED, it) },
            )
        }

    @Test
    fun `verifySecondFactorInActiveTx enforces monotonic TOTP steps and single-use recovery codes`() =
        runBlocking {
            val h = newHarness()
            assertIs<SecondFactorVerificationResult.NotRequired>(
                h.service.verifySecondFactorInActiveTx(42L, null, null, h.userRepo.now),
            )

            val setup =
                h.service.setupTotp(42L, h.validPassword).fold(onSuccess = { it }, onError = { fail("$it") })
            val confirmCode = h.totp.generateCode(setup.secret, h.userRepo.now)
            val recoveryCodes =
                h.service
                    .confirmTotp(42L, confirmCode)
                    .fold(onSuccess = { it.recoveryCodes }, onError = { fail("$it") })

            assertIs<SecondFactorVerificationResult.MfaRequired>(
                h.service.verifySecondFactorInActiveTx(42L, null, null, h.userRepo.now),
            )
            assertIs<SecondFactorVerificationResult.InvalidCode>(
                h.service.verifySecondFactorInActiveTx(42L, confirmCode, recoveryCodes[0], h.userRepo.now),
            )
            assertIs<SecondFactorVerificationResult.InvalidCode>(
                h.service.verifySecondFactorInActiveTx(42L, confirmCode, null, h.userRepo.now),
            )

            val nextTime = h.userRepo.now.plusSeconds(30)
            val nextCode = h.totp.generateCode(setup.secret, nextTime)
            assertIs<SecondFactorVerificationResult.VerifiedTotp>(
                h.service.verifySecondFactorInActiveTx(42L, nextCode, null, nextTime),
            )
            assertIs<SecondFactorVerificationResult.InvalidCode>(
                h.service.verifySecondFactorInActiveTx(42L, nextCode, null, nextTime),
            )

            assertIs<SecondFactorVerificationResult.VerifiedRecoveryCode>(
                h.service.verifySecondFactorInActiveTx(42L, null, recoveryCodes[0], nextTime),
            )
            // Login audit emission is owned by UserLoginOperationsI to avoid duplicate audit rows.
            assertEquals(SecurityAuditEventType.MFA_ENABLED, h.auditEntries.last().eventType)
            assertIs<SecondFactorVerificationResult.InvalidCode>(
                h.service.verifySecondFactorInActiveTx(42L, null, recoveryCodes[0], nextTime),
            )
            val recoveryValues = h.mfaRepo.recoveryCodes.values
            val usedCodeCount = recoveryValues.count { it != null }
            assertEquals(1, usedCodeCount)
        }

    @Test
    fun `disableTotp checks enabled state, exclusive factor, and clears all MFA state`() =
        runBlocking {
            val h = newHarness()
            h.service.disableTotp(42L, h.validPassword, "000000", null).fold(
                onSuccess = { fail("expected MFA_NOT_ENABLED") },
                onError = { assertEquals(MfaError.MFA_NOT_ENABLED, it) },
            )

            val setup =
                h.service.setupTotp(42L, h.validPassword).fold(onSuccess = { it }, onError = { fail("$it") })
            val confirmCode = h.totp.generateCode(setup.secret, h.userRepo.now)
            val recoveryCodes =
                h.service
                    .confirmTotp(42L, confirmCode)
                    .fold(onSuccess = { it.recoveryCodes }, onError = { fail("$it") })

            h.service.disableTotp(42L, h.validPassword, null, null).fold(
                onSuccess = { fail("expected INVALID_MFA_CODE") },
                onError = { assertEquals(MfaError.INVALID_MFA_CODE, it) },
            )
            h.service.disableTotp(42L, h.validPassword, confirmCode, recoveryCodes[0]).fold(
                onSuccess = { fail("expected INVALID_MFA_CODE when both provided") },
                onError = { assertEquals(MfaError.INVALID_MFA_CODE, it) },
            )

            h.service.disableTotp(42L, h.validPassword, null, recoveryCodes[1]).fold(
                onSuccess = {},
                onError = { fail("disable with recovery code failed: $it") },
            )
            assertFalse(h.mfaRepo.record?.isTotpEnabled == true)
            assertNull(h.mfaRepo.record?.totpSecretEncrypted)
            assertNull(h.mfaRepo.record?.totpPendingSecretEncrypted)
            assertNull(h.mfaRepo.record?.lastUsedTotpStep)
            assertTrue(h.mfaRepo.recoveryCodes.isEmpty())
            assertEquals(SecurityAuditEventType.MFA_DISABLED, h.auditEntries.last().eventType)
        }
}

private data class MfaTestHarness(
    val service: TotpMfaServiceI,
    val userRepo: InMemoryUserRepo,
    val mfaRepo: InMemoryUserMfaRepo,
    val totp: TotpGeneratorVerifier,
    val auditEntries: MutableList<SecurityAuditEntry>,
    val validPassword: String,
    val passwordVerifyCount: () -> Int,
)

private class TrackingTransactionalRunner : TransactionalRunner {
    var inTransaction = false
        private set

    override suspend fun <T> transactional(block: suspend () -> T): T {
        val wasInTx = inTransaction
        inTransaction = true
        return try {
            block()
        } finally {
            inTransaction = wasInTx
        }
    }

    override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
        transactional { block().value }
}

private class InMemoryUserMfaRepo(
    userId: Long,
) : UserMfaRepository {
    var record: UserMfaRecord? = UserMfaRecord(userId, null, null, null, null)
    val recoveryCodes = mutableMapOf<String, Instant?>()

    override suspend fun findMfaRecord(userId: Long): UserMfaRecord? = record?.takeIf { it.userId == userId }

    override suspend fun stagePendingTotpSecret(
        userId: Long,
        encryptedSecret: String,
    ) {
        require(encryptedSecret.isNotBlank()) { "Encrypted pending TOTP secret must not be blank" }
        record = record?.takeIf { it.userId == userId }?.copy(totpPendingSecretEncrypted = encryptedSecret)
    }

    override suspend fun activateTotp(
        userId: Long,
        encryptedSecret: String,
        enabledAt: Instant,
        initialStep: Long,
    ) {
        require(encryptedSecret.isNotBlank()) { "Encrypted TOTP secret must not be blank" }
        require(initialStep >= 0L) { "Initial TOTP step must be non-negative" }
        record =
            record?.takeIf { it.userId == userId }?.copy(
                totpSecretEncrypted = encryptedSecret,
                totpPendingSecretEncrypted = null,
                totpEnabledAt = enabledAt,
                lastUsedTotpStep = initialStep,
            )
    }

    override suspend fun disableTotp(userId: Long) {
        record =
            record?.takeIf { it.userId == userId }?.copy(
                totpSecretEncrypted = null,
                totpPendingSecretEncrypted = null,
                totpEnabledAt = null,
                lastUsedTotpStep = null,
            )
        recoveryCodes.clear()
    }

    override suspend fun updateLastUsedTotpStep(
        userId: Long,
        step: Long,
    ) {
        require(step >= 0L) { "TOTP step must be non-negative" }
        val current = record?.takeIf { it.userId == userId }
        val isMonotonic = current != null && (current.lastUsedTotpStep == null || current.lastUsedTotpStep < step)
        check(isMonotonic) { "Non-monotonic TOTP step rejected for userId=$userId" }
        record = current.copy(lastUsedTotpStep = step)
    }

    override suspend fun replaceRecoveryCodes(
        userId: Long,
        codeHashes: List<String>,
        createdAt: Instant,
    ) {
        recoveryCodes.clear()
        codeHashes.forEach { hash -> recoveryCodes[hash] = null }
    }

    override suspend fun consumeRecoveryCode(
        userId: Long,
        candidateHashes: List<String>,
        usedAt: Instant,
    ): Boolean {
        val match = candidateHashes.firstOrNull { hash -> hash in recoveryCodes && recoveryCodes[hash] == null }
        return if (match != null) {
            recoveryCodes[match] = usedAt
            true
        } else {
            false
        }
    }
}

@Suppress("TooManyFunctions")
private class InMemoryUserRepo(
    var user: User?,
    initialNow: Instant,
) : UserRepository {
    var now: Instant = initialNow

    override suspend fun findUser(email: String): User? = user?.takeIf { it.email == email }

    override suspend fun findUserById(userId: Long): User? = user?.takeIf { it.id == userId }

    override suspend fun findContactInfosByIds(userIds: Collection<Long>): Map<Long, DriverContactInfo> = emptyMap()

    override suspend fun findUserByEmailForUpdate(email: String): User? = findUser(email)

    override suspend fun findUserByIdForUpdate(userId: Long): User? = findUserById(userId)

    override suspend fun currentDatabaseTime(): Instant = now

    override suspend fun deleteUser(userId: Long): Boolean {
        val matches = user?.id == userId
        if (matches) user = null
        return matches
    }

    override suspend fun purgeExpiredAuthenticationTokens(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
    ): Int = 0

    override suspend fun createUser(
        email: String,
        password: String,
        name: String,
        role: UserRole,
        phoneNumber: String?,
        whatsappNumber: String?,
        viberNumber: String?,
        messengerUsername: String?,
    ): User? = null

    override suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
    ): Long = 1L

    override suspend fun markRefreshTokenRotated(
        tokenId: Long,
        rotatedToTokenId: Long,
        rotatedAt: Instant,
    ) = Unit

    override suspend fun isRefreshTokenActive(
        tokenId: Long,
        databaseNow: Instant,
    ): Boolean = false

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        token: String,
    ): TokenValidationResult = TokenValidationResult.NotFound

    override suspend fun activeTokenFamilyExpiresAt(
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ): Instant? = null

    override suspend fun recordFailedLogin(
        userId: Long,
        lockUntil: Instant?,
    ) = Unit

    override suspend fun updateLoginFailureState(
        userId: Long,
        failedAttempts: Int,
        lockedUntil: Instant?,
    ) {
        user =
            user?.takeIf { it.id == userId }?.copy(
                failedLoginAttempts = failedAttempts,
                lockedUntil = lockedUntil,
            )
    }

    override suspend fun resetFailedLogins(userId: Long) {
        user =
            user?.takeIf { it.id == userId }?.copy(
                failedLoginAttempts = 0,
                lockedUntil = null,
            )
    }

    override suspend fun revokeTokenFamily(familyId: String) = Unit

    override suspend fun revokeAllTokensForUser(userId: Long) = Unit

    override suspend fun revokeSpecificRefreshToken(
        userId: Long,
        token: String,
    ) = Unit

    override suspend fun createVerificationToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    ) = Unit

    override suspend fun findVerificationToken(token: String): VerificationTokenRecord? = null

    override suspend fun latestVerificationTokenCreatedAt(userId: Long): Instant? = null

    override suspend fun markTokenUsed(tokenId: Long): Boolean = false

    override suspend fun markEmailVerified(userId: Long) = Unit

    override suspend fun invalidateVerificationTokens(userId: Long) = Unit

    override suspend fun createPasswordResetToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    ) = Unit

    override suspend fun findPasswordResetToken(token: String): PasswordResetToken? = null

    override suspend fun markPasswordResetTokenUsed(
        tokenId: Long,
        usedAt: Instant,
    ): Boolean = false

    override suspend fun invalidatePasswordResetTokens(userId: Long) = Unit

    override suspend fun updatePassword(
        userId: Long,
        newPasswordHash: String,
    ) = Unit

    override suspend fun updateContactInfo(
        userId: Long,
        contactInfo: UserContactInfo,
        expectedVersion: Long,
    ): Boolean = false
}
