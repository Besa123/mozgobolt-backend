/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.security.GeneratedRefreshToken
import com.mozgobolt.core.domain.security.PasswordBreachCheckError
import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.core.domain.validation.PasswordValidationError
import com.mozgobolt.core.domain.validation.PasswordValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.compliance.domain.ErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.FakeDeviceInstallationRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserEmailOutboxRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.PasswordResetToken
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserEmailOutboxDelivery
import com.mozgobolt.feature.user.domain.model.UserEmailType
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerificationTokenRecord
import com.mozgobolt.feature.user.domain.model.isDpopBindingMatch
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.fail

data class Harness(
    val service: UserServiceI,
    val sessionService: UserSessionServiceI,
    val repository: FakeUserRepository,
    val passwordValidator: FakePasswordValidator,
    val emailOutbox: RecordingUserEmailOutboxRepository,
    val passwordService: CountingPasswordService,
    val tokenManager: FakeTokenManager,
    val assignmentTerminator: FakeVehicleAssignmentSessionTerminator,
    val syncService: FakeSyncService,
    val appConfig: AppConfig,
    val deviceInstallationRepository: FakeDeviceInstallationRepository,
    val auditEntries: MutableList<SecurityAuditEntry>,
)

fun newHarness(): Harness {
    val repository = FakeUserRepository()
    val emailOutbox = RecordingUserEmailOutboxRepository()
    val passwordService = CountingPasswordService()
    val tokenManager = FakeTokenManager()
    val passwordValidator = FakePasswordValidator()
    val assignmentTerminator = FakeVehicleAssignmentSessionTerminator()
    val syncService = FakeSyncService()
    val deviceInstallationRepository = FakeDeviceInstallationRepository()
    val auditEntries = mutableListOf<SecurityAuditEntry>()
    val auditLog =
        object : SecurityAuditLog {
            override fun appendInCurrentTransaction(entry: SecurityAuditEntry) {
                auditEntries += entry
            }
        }
    val emailValidator = StandardEmailValidator()
    val appConfig =
        AppConfig(
            database = AppConfig.Database(url = "unused", user = "unused", password = "unused"),
            jwt = AppConfig.Jwt(secret = "unused", issuer = "unused", audience = "unused"),
            security = AppConfig.Security(passwordPepper = "unused"),
            cors = AppConfig.Cors(),
            email = AppConfig.Email(verificationTokenExpirationHours = 24),
        )
    val tx = NoopTransactionalRunner()
    val revocationBus = SessionRevocationBus()
    val preparedAccountOperations =
        PreparedAccountOperationsI(
            userRepository = repository,
            passwordService = passwordService,
            tokenManager = tokenManager,
            passwordValidator = passwordValidator,
            emailValidator = emailValidator,
            emailOutboxRepository = emailOutbox,
            appConfig = appConfig,
            tx = tx,
            revocationBus = revocationBus,
            deviceInstallationRepository = deviceInstallationRepository,
            syncService = syncService,
            auditLog = auditLog,
            vehicleAssignmentSessionTerminator = assignmentTerminator,
        )
    val service =
        UserServiceI(
            userRepository = repository,
            passwordService = passwordService,
            tokenManager = tokenManager,
            emailValidator = emailValidator,
            emailOutboxRepository = emailOutbox,
            appConfig = appConfig,
            syncService = syncService,
            tx = tx,
            revocationBus = revocationBus,
            auditLog = auditLog,
            vehicleAssignmentSessionTerminator = assignmentTerminator,
            totpMfaService = NoOpTotpMfaService,
            preparedAccountOperations = preparedAccountOperations,
        )
    val sessionService =
        UserSessionServiceI(
            userRepository = repository,
            passwordService = passwordService,
            vehicleAssignmentSessionTerminator = assignmentTerminator,
            accountDeletionSyncChangePlanner = { emptyList() },
            syncService = syncService,
            tx = tx,
            revocationBus = revocationBus,
            idempotencyEraser = {},
            auditLog = auditLog,
            deviceInstallationRepository = deviceInstallationRepository,
            tokenManager = tokenManager,
        )
    return Harness(
        service,
        sessionService,
        repository,
        passwordValidator,
        emailOutbox,
        passwordService,
        tokenManager,
        assignmentTerminator,
        syncService,
        appConfig,
        deviceInstallationRepository,
        auditEntries,
    )
}

object NoOpTotpMfaService : TotpMfaService {
    override suspend fun setupTotp(
        userId: Long,
        currentPassword: String,
    ): AppResult<TotpSetupResult, MfaError> = error("setupTotp is not stubbed in NoOpTotpMfaService")

    override suspend fun confirmTotp(
        userId: Long,
        totpCode: String,
    ): AppResult<TotpConfirmResult, MfaError> = error("confirmTotp is not stubbed in NoOpTotpMfaService")

    override suspend fun disableTotp(
        userId: Long,
        currentPassword: String,
        totpCode: String?,
        recoveryCode: String?,
    ): AppResult<Unit, MfaError> = error("disableTotp is not stubbed in NoOpTotpMfaService")

    override suspend fun verifySecondFactorInActiveTx(
        userId: Long,
        totpCode: String?,
        recoveryCode: String?,
        databaseNow: Instant,
    ): SecondFactorVerificationResult = SecondFactorVerificationResult.NotRequired
}

@Suppress("LongParameterList")
fun testUserService(
    userRepository: UserRepository,
    passwordService: PasswordService,
    tokenManager: TokenManager,
    passwordValidator: PasswordValidator,
    emailValidator: EmailValidator,
    emailOutboxRepository: UserEmailOutboxRepository,
    appConfig: AppConfig,
    syncService: SyncService,
    tx: TransactionalRunner,
    revocationBus: SessionRevocationBus = SessionRevocationBus(),
    auditLog: SecurityAuditLog = NoOpSecurityAuditLog,
    vehicleAssignmentSessionTerminator: VehicleAssignmentSessionTerminator = FakeVehicleAssignmentSessionTerminator(),
    totpMfaService: TotpMfaService = NoOpTotpMfaService,
    deviceInstallationRepository: DeviceInstallationRepository = FakeDeviceInstallationRepository(),
    preparedAccountOperations: PreparedAccountOperations =
        PreparedAccountOperationsI(
            userRepository = userRepository,
            passwordService = passwordService,
            tokenManager = tokenManager,
            passwordValidator = passwordValidator,
            emailValidator = emailValidator,
            emailOutboxRepository = emailOutboxRepository,
            appConfig = appConfig,
            tx = tx,
            revocationBus = revocationBus,
            deviceInstallationRepository = deviceInstallationRepository,
            syncService = syncService,
            auditLog = auditLog,
            vehicleAssignmentSessionTerminator = vehicleAssignmentSessionTerminator,
        ),
): UserServiceI =
    UserServiceI(
        userRepository = userRepository,
        passwordService = passwordService,
        tokenManager = tokenManager,
        emailValidator = emailValidator,
        emailOutboxRepository = emailOutboxRepository,
        appConfig = appConfig,
        syncService = syncService,
        tx = tx,
        revocationBus = revocationBus,
        auditLog = auditLog,
        vehicleAssignmentSessionTerminator = vehicleAssignmentSessionTerminator,
        totpMfaService = totpMfaService,
        preparedAccountOperations = preparedAccountOperations,
    )

@Suppress("LongParameterList")
fun testUserSessionService(
    userRepository: UserRepository,
    passwordService: PasswordService,
    vehicleAssignmentSessionTerminator: VehicleAssignmentSessionTerminator,
    accountDeletionSyncChangePlanner: AccountDeletionSyncChangePlanner = { emptyList() },
    syncService: SyncService,
    tx: TransactionalRunner,
    revocationBus: SessionRevocationBus = SessionRevocationBus(),
    idempotencyEraser: suspend (userId: Long) -> Unit = {},
    auditLog: SecurityAuditLog = NoOpSecurityAuditLog,
    deviceInstallationRepository: DeviceInstallationRepository = FakeDeviceInstallationRepository(),
    tokenManager: TokenManager = FakeTokenManager(),
    legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
    erasureTombstoneRecorder: ErasureTombstoneRecorder = NoOpErasureTombstoneRecorder,
    vehiclePhotoConsentEraser: suspend (userId: Long) -> Int = { 0 },
    moderationReportEraser: suspend (userId: Long) -> Int = { 0 },
): UserSessionServiceI =
    UserSessionServiceI(
        userRepository = userRepository,
        passwordService = passwordService,
        vehicleAssignmentSessionTerminator = vehicleAssignmentSessionTerminator,
        accountDeletionSyncChangePlanner = accountDeletionSyncChangePlanner,
        syncService = syncService,
        tx = tx,
        revocationBus = revocationBus,
        idempotencyEraser = idempotencyEraser,
        auditLog = auditLog,
        deviceInstallationRepository = deviceInstallationRepository,
        tokenManager = tokenManager,
        legalHoldChecker = legalHoldChecker,
        erasureTombstoneRecorder = erasureTombstoneRecorder,
        vehiclePhotoConsentEraser = vehiclePhotoConsentEraser,
        moderationReportEraser = moderationReportEraser,
    )

fun <T> assertError(
    expected: T,
    result: AppResult<*, T>,
) {
    result.fold(
        onSuccess = { fail("expected an error, but the result was successful") },
        onError = { actual -> assertEquals(expected, actual) },
    )
}

class FakePasswordValidator : PasswordValidator {
    var breachCheckResult: AppResult<Boolean, PasswordBreachCheckError> = AppResult.Success(false)
    val checkedPasswords = mutableListOf<String>()

    override suspend fun validate(password: String): AppResult<Unit, PasswordValidationError> {
        if (!PasswordPolicy.isValid(password)) return AppResult.Error(PasswordValidationError.INVALID)
        checkedPasswords += password
        return when (val result = breachCheckResult) {
            is AppResult.Success -> {
                if (result.data) {
                    AppResult.Error(PasswordValidationError.INVALID)
                } else {
                    AppResult.Success(Unit)
                }
            }

            is AppResult.Error -> {
                AppResult.Error(PasswordValidationError.BREACH_CHECK_UNAVAILABLE)
            }
        }
    }
}

class CountingPasswordService : PasswordService {
    var verifyCallCount: Int = 0
        private set
    var verifyDelayMillis: Long = 0

    override suspend fun hashPassword(password: String): String = "hashed:$password"

    override suspend fun verifyPassword(
        password: String,
        hash: String,
    ): Boolean {
        verifyCallCount++
        if (verifyDelayMillis > 0) delay(verifyDelayMillis)
        return hash == "hashed:$password"
    }
}

class FakeTokenManager : TokenManager {
    private var counter = 0
    val generatedRefreshTokens = mutableListOf<GeneratedRefreshToken>()
    var lastGeneratedAccessFamilyId: String? = null
        private set
    var lastAccessTokenIssuedAt: Instant? = null
        private set
    var hashTokenForStorageCallCount: Int = 0
        private set

    override fun generateAccessToken(
        userId: Long,
        role: String,
        familyId: String,
        issuedAt: Instant,
    ): String {
        lastGeneratedAccessFamilyId = familyId
        lastAccessTokenIssuedAt = issuedAt
        return "access:$userId:$role:$familyId:${counter++}"
    }

    override fun generateRefreshToken(
        userId: Long,
        issuedAt: Instant,
        familyExpiresAt: Instant?,
    ): GeneratedRefreshToken {
        val rollingExpiry = issuedAt.plus(Duration.ofDays(7)).truncatedTo(ChronoUnit.SECONDS)
        val expiresAt =
            familyExpiresAt
                ?.truncatedTo(ChronoUnit.SECONDS)
                ?.let { minOf(rollingExpiry, it) }
                ?: rollingExpiry
        return GeneratedRefreshToken("refresh:$userId:${counter++}", expiresAt)
            .also(generatedRefreshTokens::add)
    }

    override fun verifyAndGetUserIdFromRefreshToken(token: String): Long? =
        token
            .takeIf { it.startsWith("refresh:") }
            ?.split(":")
            ?.getOrNull(1)
            ?.toLongOrNull()

    override fun hashTokenForStorage(token: String): String {
        hashTokenForStorageCallCount++
        return "hash:$token"
    }
}

class FakeVehicleAssignmentSessionTerminator : VehicleAssignmentSessionTerminator {
    val endedForUsers = mutableListOf<Long>()
    val notifiedAssignments = mutableListOf<VehicleAssignment>()
    var activeAssignment: VehicleAssignment? = null

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
        activeAssignment?.takeIf { it.vendorUserId == vendorUserId }

    override suspend fun endActiveAssignmentForVendor(vendorUserId: Long): VehicleAssignment? {
        endedForUsers += vendorUserId
        return activeAssignment.also { activeAssignment = null }
    }

    override suspend fun endActiveAssignmentForSession(
        vendorUserId: Long,
        sessionFamilyId: String,
    ): VehicleAssignment? {
        endedForUsers += vendorUserId
        if (activeAssignment?.sessionFamilyId != sessionFamilyId) return null
        return activeAssignment.also { activeAssignment = null }
    }

    override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) {
        notifiedAssignments += assignments
    }
}

class RecordingUserEmailOutboxRepository : UserEmailOutboxRepository {
    data class QueuedEmail(
        val id: Long,
        val userId: Long,
        val type: UserEmailType,
        val tokenHash: String,
        val rawToken: String,
        val expiresAt: Instant,
    )

    val history = mutableListOf<QueuedEmail>()
    private val cancelledIds = mutableSetOf<Long>()
    val pending: List<QueuedEmail>
        get() = history.filterNot { it.id in cancelledIds }
    val verificationEmails: List<QueuedEmail>
        get() = history.filter { it.type == UserEmailType.VERIFICATION }
    val passwordResetEmails: List<QueuedEmail>
        get() = history.filter { it.type == UserEmailType.PASSWORD_RESET }
    var failureToThrow: Throwable? = null
    private var nextId = 1L

    override suspend fun currentDatabaseTime(): Instant = Instant.now()

    override suspend fun enqueue(
        userId: Long,
        type: UserEmailType,
        tokenHash: String,
        rawToken: String,
        expiresAt: Instant,
    ) {
        failureToThrow?.let { throw it }
        history += QueuedEmail(nextId++, userId, type, tokenHash, rawToken, expiresAt)
    }

    override suspend fun cancelPending(
        userId: Long,
        type: UserEmailType,
    ) {
        history.filter { it.userId == userId && it.type == type }.forEach { cancelledIds += it.id }
    }

    override suspend fun purgeExpired(now: Instant): Int {
        val expiredIds = history.filter { it.expiresAt.isBefore(now) }.map(QueuedEmail::id).toSet()
        history.removeAll { it.id in expiredIds }
        cancelledIds.removeAll(expiredIds)
        return expiredIds.size
    }

    override suspend fun claimBatch(
        now: Instant,
        leaseUntil: Instant,
        limit: Int,
    ): List<UserEmailOutboxDelivery> = error("not exercised by service tests")

    override suspend fun isCurrent(
        id: Long,
        leaseToken: String,
        now: Instant,
    ): Boolean = error("not exercised by service tests")

    override suspend fun markDelivered(
        id: Long,
        leaseToken: String,
    ): Boolean = error("not exercised by service tests")

    override suspend fun discard(
        id: Long,
        leaseToken: String,
    ): Boolean = error("not exercised by service tests")

    override suspend fun scheduleRetry(
        id: Long,
        leaseToken: String,
        nextAttemptAt: Instant,
        failureType: String,
    ): Boolean = error("not exercised by service tests")

    override suspend fun markFailed(
        id: Long,
        leaseToken: String,
        failedAt: Instant,
        failureType: String,
    ): Boolean = error("not exercised by service tests")
}

class NoopTransactionalRunner : TransactionalRunner {
    override suspend fun <T> transactional(block: suspend () -> T): T = block()

    override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T = block().value
}

class FakeUserRepository : UserRepository {
    private data class RefreshTokenRecord(
        val id: Long,
        val userId: Long,
        val token: String,
        val familyId: String,
        val expiresAt: Instant,
        val familyExpiresAt: Instant,
        val isRevoked: Boolean,
        val rotatedAt: Instant? = null,
        val rotatedToTokenId: Long? = null,
        val dpopJkt: String? = null,
    )

    private val usersById = mutableMapOf<Long, User>()
    private val refreshTokens = mutableMapOf<Long, RefreshTokenRecord>()
    private val verificationTokens = mutableMapOf<Long, VerificationTokenRecord>()
    private val verificationTokenCreatedAtById = mutableMapOf<Long, Instant>()
    private val passwordResetTokens = mutableMapOf<Long, PasswordResetToken>()
    var failNextVerificationTokenClaim = false
    var failNextPasswordResetTokenClaim = false
    var returnNullOnNextLockedUserRead = false
    var lockUntilOnNextLockedUserRead: Instant? = null
    var passwordHashOnNextLockedUserRead: String? = null
    var failedLoginAttemptsOnNextLockedUserRead: Int? = null
    var removeVerificationTokenOnSecondLookup = false
    var expireVerificationTokenOnSecondLookup = false
    var removePasswordResetTokenOnSecondLookup = false
    var expirePasswordResetTokenOnSecondLookup = false
    var databaseNow: Instant? = null
    var databaseNowAfterNextRefreshTokenClaim: Instant? = null
    val authenticationTokenPurgeCutoffs = mutableListOf<Pair<Instant, Instant>>()
    var authenticationTokensToPurge = 0
    val storedRefreshTokenExpirations: List<Pair<Instant, Instant>>
        get() = refreshTokens.values.map { it.expiresAt to it.familyExpiresAt }
    private var verificationTokenLookupCount = 0
    private var passwordResetTokenLookupCount = 0
    private var nextUserId = 1L
    private var nextRefreshTokenId = 1L
    private var nextVerificationTokenId = 1L
    private var nextPasswordResetTokenId = 1L

    fun seedVerifiedUser(
        email: String,
        password: String,
        verified: Boolean = true,
        role: UserRole = UserRole.BUYER,
    ): User {
        val user =
            User(
                id = nextUserId++,
                email = email,
                name = "Seeded User",
                passwordHash = "hashed:$password",
                role = role,
                isEmailVerified = verified,
            )
        usersById[user.id] = user
        return user
    }

    fun hasVerificationToken(userId: Long): Boolean = verificationTokens.values.any { it.userId == userId }

    fun hasPasswordResetToken(userId: Long): Boolean = passwordResetTokens.values.any { it.userId == userId }

    override suspend fun findUser(email: String): User? = usersById.values.find { it.email == email }

    override suspend fun findUserByEmailForUpdate(email: String): User? =
        usersById.values.find { it.email.equals(email, ignoreCase = true) }

    override suspend fun currentDatabaseTime(): Instant = databaseNow ?: Instant.now()

    override suspend fun updateContactInfo(
        userId: Long,
        contactInfo: UserContactInfo,
        expectedVersion: Long,
    ): Boolean {
        val user = usersById[userId] ?: return false
        if (user.version != expectedVersion) return false
        usersById[userId] =
            user.copy(
                phoneNumber = contactInfo.phoneNumber,
                phoneNumberVisible = contactInfo.phoneNumberVisible,
                whatsappNumber = contactInfo.whatsappNumber,
                whatsappVisible = contactInfo.whatsappVisible,
                viberNumber = contactInfo.viberNumber,
                viberVisible = contactInfo.viberVisible,
                messengerUsername = contactInfo.messengerUsername,
                messengerVisible = contactInfo.messengerVisible,
                version = expectedVersion + 1L,
            )
        return true
    }

    override suspend fun findUserById(userId: Long): User? = usersById[userId]

    override suspend fun findContactInfosByIds(userIds: Collection<Long>): Map<Long, DriverContactInfo> {
        val distinctIds = userIds.toSet()
        if (distinctIds.isEmpty()) return emptyMap()
        return distinctIds
            .mapNotNull { id ->
                usersById[id]?.let { user ->
                    id to
                        DriverContactInfo(
                            displayName = user.name,
                            phoneNumber = user.phoneNumber.takeIf { user.phoneNumberVisible },
                            whatsappNumber = user.whatsappNumber.takeIf { user.whatsappVisible },
                            viberNumber = user.viberNumber.takeIf { user.viberVisible },
                            messengerUsername = user.messengerUsername.takeIf { user.messengerVisible },
                        )
                }
            }.toMap()
    }

    override suspend fun deleteUser(userId: Long): Boolean {
        if (usersById.remove(userId) == null) return false
        refreshTokens.entries.removeAll { it.value.userId == userId }
        verificationTokens.entries.removeAll { it.value.userId == userId }
        passwordResetTokens.entries.removeAll { it.value.userId == userId }
        return true
    }

    override suspend fun purgeExpiredAuthenticationTokens(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
    ): Int {
        authenticationTokenPurgeCutoffs += databaseNow to oneTimeTokenRetentionCutoff
        return authenticationTokensToPurge
    }

    override suspend fun findUserByIdForUpdate(userId: Long): User? {
        if (returnNullOnNextLockedUserRead) {
            returnNullOnNextLockedUserRead = false
            return null
        }

        val user = usersById[userId] ?: return null
        val updated =
            user.copy(
                lockedUntil = lockUntilOnNextLockedUserRead ?: user.lockedUntil,
                passwordHash = passwordHashOnNextLockedUserRead ?: user.passwordHash,
                failedLoginAttempts = failedLoginAttemptsOnNextLockedUserRead ?: user.failedLoginAttempts,
            )
        lockUntilOnNextLockedUserRead = null
        passwordHashOnNextLockedUserRead = null
        failedLoginAttemptsOnNextLockedUserRead = null
        usersById[userId] = updated
        return updated
    }

    override suspend fun createUser(
        email: String,
        password: String,
        name: String,
        role: UserRole,
        phoneNumber: String?,
        whatsappNumber: String?,
        viberNumber: String?,
        messengerUsername: String?,
    ): User? {
        if (usersById.values.any { it.email == email }) return null

        val user =
            User(
                id = nextUserId++,
                email = email,
                name = name,
                passwordHash = password,
                role = role,
                phoneNumber = phoneNumber,
                whatsappNumber = whatsappNumber,
                viberNumber = viberNumber,
                messengerUsername = messengerUsername,
            )
        usersById[user.id] = user
        return user
    }

    override suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
    ): Long =
        saveRefreshToken(
            userId = userId,
            token = token,
            familyId = familyId,
            tokenExpiresAt = tokenExpiresAt,
            familyExpiresAt = familyExpiresAt,
            dpopJkt = null,
            userAgentSummary = null,
            lastUsedAt = currentDatabaseTime(),
        )

    @Suppress("LongParameterList")
    override suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
        dpopJkt: String?,
        userAgentSummary: String?,
        lastUsedAt: Instant,
    ): Long {
        require(tokenExpiresAt <= familyExpiresAt) {
            "Refresh-token expiry must not exceed its family expiry"
        }

        val id = nextRefreshTokenId++
        refreshTokens[id] =
            RefreshTokenRecord(
                id = id,
                userId = userId,
                token = token,
                familyId = familyId,
                expiresAt = tokenExpiresAt,
                familyExpiresAt = familyExpiresAt,
                isRevoked = false,
                dpopJkt = dpopJkt,
            )
        return id
    }

    override suspend fun markRefreshTokenRotated(
        tokenId: Long,
        rotatedToTokenId: Long,
        rotatedAt: Instant,
    ) {
        val existing = refreshTokens[tokenId] ?: return
        refreshTokens[tokenId] =
            existing.copy(
                rotatedAt = rotatedAt,
                rotatedToTokenId = rotatedToTokenId,
            )
    }

    override suspend fun isRefreshTokenActive(
        tokenId: Long,
        databaseNow: Instant,
    ): Boolean {
        val record = refreshTokens[tokenId] ?: return false
        return !record.isRevoked &&
            record.expiresAt.isAfter(databaseNow) &&
            record.familyExpiresAt.isAfter(databaseNow)
    }

    override suspend fun findRefreshTokenFamilyId(
        userId: Long,
        candidateTokenHashes: List<String>,
    ): String? {
        val candidateSet = candidateTokenHashes.toSet()
        return refreshTokens.values
            .firstOrNull { record -> record.userId == userId && record.token in candidateSet }
            ?.familyId
    }

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        token: String,
    ): TokenValidationResult = validateAndRevokeRefreshToken(userId, listOf(token), callerDpopJkt = null)

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
        callerDpopJkt: String?,
    ): TokenValidationResult {
        val candidateSet = candidateTokenHashes.toSet()
        val entry =
            refreshTokens.entries.find { (_, record) -> record.userId == userId && record.token in candidateSet }
                ?: return TokenValidationResult.NotFound
        val record = entry.value
        val now = currentDatabaseTime()
        val isUnexpired = record.expiresAt.isAfter(now) && record.familyExpiresAt.isAfter(now)
        return when {
            !isUnexpired -> {
                TokenValidationResult.NotFound
            }

            record.isRevoked -> {
                TokenValidationResult.AlreadyRevoked(
                    familyId = record.familyId,
                    rotatedAt = record.rotatedAt,
                    rotatedToTokenId = record.rotatedToTokenId,
                    dpopJkt = record.dpopJkt,
                )
            }

            !isDpopBindingMatch(record.dpopJkt, callerDpopJkt) -> {
                TokenValidationResult.DpopMismatch
            }

            else -> {
                refreshTokens[entry.key] = record.copy(isRevoked = true)
                databaseNowAfterNextRefreshTokenClaim?.let {
                    databaseNow = it
                    databaseNowAfterNextRefreshTokenClaim = null
                }
                TokenValidationResult.Valid(
                    familyId = record.familyId,
                    familyExpiresAt = record.familyExpiresAt,
                    tokenId = record.id,
                    dpopJkt = record.dpopJkt,
                )
            }
        }
    }

    override suspend fun activeTokenFamilyExpiresAt(
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ): Instant? =
        refreshTokens.values
            .firstOrNull {
                it.userId == userId &&
                    it.familyId == familyId &&
                    !it.isRevoked &&
                    it.expiresAt.isAfter(databaseNow) &&
                    it.familyExpiresAt.isAfter(databaseNow)
            }?.familyExpiresAt

    override suspend fun recordFailedLogin(
        userId: Long,
        lockUntil: Instant?,
    ) {
        val user = usersById[userId] ?: return
        usersById[userId] = user.copy(failedLoginAttempts = user.failedLoginAttempts + 1, lockedUntil = lockUntil)
    }

    override suspend fun updateLoginFailureState(
        userId: Long,
        failedAttempts: Int,
        lockedUntil: Instant?,
    ) {
        val user = usersById[userId] ?: return
        usersById[userId] = user.copy(failedLoginAttempts = failedAttempts, lockedUntil = lockedUntil)
    }

    override suspend fun resetFailedLogins(userId: Long) {
        val user = usersById[userId] ?: return
        usersById[userId] = user.copy(failedLoginAttempts = 0, lockedUntil = null)
    }

    override suspend fun revokeTokenFamily(familyId: String) {
        revokeWhere { it.familyId == familyId }
    }

    override suspend fun revokeAllTokensForUser(userId: Long) {
        revokeWhere { it.userId == userId }
    }

    override suspend fun revokeSpecificRefreshToken(
        userId: Long,
        token: String,
    ) {
        revokeWhere { it.userId == userId && it.token == token }
    }

    private fun revokeWhere(predicate: (RefreshTokenRecord) -> Boolean) {
        refreshTokens.entries
            .filter { (_, record) -> predicate(record) }
            .forEach { (id, record) -> refreshTokens[id] = record.copy(isRevoked = true) }
    }

    override suspend fun createVerificationToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    ) {
        val id = nextVerificationTokenId++
        verificationTokens[id] = VerificationTokenRecord(id, userId, token, expiresAt, used = false)
        verificationTokenCreatedAtById[id] = currentDatabaseTime()
    }

    override suspend fun findVerificationToken(token: String): VerificationTokenRecord? {
        val entry = verificationTokens.entries.find { it.value.token == token } ?: return null
        verificationTokenLookupCount++
        if (verificationTokenLookupCount == 2 && removeVerificationTokenOnSecondLookup) {
            verificationTokens.remove(entry.key)
            return null
        }
        if (verificationTokenLookupCount == 2 && expireVerificationTokenOnSecondLookup) {
            val expired = entry.value.copy(expiresAt = currentDatabaseTime().minusSeconds(1))
            verificationTokens[entry.key] = expired
            return expired
        }
        return entry.value
    }

    override suspend fun latestVerificationTokenCreatedAt(userId: Long): Instant? =
        verificationTokens.values
            .filter { it.userId == userId }
            .mapNotNull { verificationTokenCreatedAtById[it.id] }
            .maxOrNull()

    override suspend fun markTokenUsed(tokenId: Long): Boolean {
        if (failNextVerificationTokenClaim) {
            failNextVerificationTokenClaim = false
            return false
        }
        val record = verificationTokens[tokenId] ?: return false
        if (record.used) return false
        verificationTokens[tokenId] = record.copy(used = true)
        return true
    }

    override suspend fun markEmailVerified(userId: Long) {
        val user = usersById[userId] ?: return
        usersById[userId] = user.copy(isEmailVerified = true, version = user.version + 1L)
    }

    override suspend fun invalidateVerificationTokens(userId: Long) {
        verificationTokens.replaceAll { _, record -> if (record.userId == userId) record.copy(used = true) else record }
    }

    override suspend fun createPasswordResetToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    ) {
        val id = nextPasswordResetTokenId++
        passwordResetTokens[id] =
            PasswordResetToken(
                id = id,
                userId = userId,
                token = token,
                expiresAt = expiresAt,
                used = false,
                usedAt = null,
                createdAt = currentDatabaseTime(),
            )
    }

    override suspend fun findPasswordResetToken(token: String): PasswordResetToken? {
        val entry = passwordResetTokens.entries.find { it.value.token == token } ?: return null
        passwordResetTokenLookupCount++
        if (passwordResetTokenLookupCount == 2 && removePasswordResetTokenOnSecondLookup) {
            passwordResetTokens.remove(entry.key)
            return null
        }
        if (passwordResetTokenLookupCount == 2 && expirePasswordResetTokenOnSecondLookup) {
            val expired = entry.value.copy(expiresAt = currentDatabaseTime().minusSeconds(1))
            passwordResetTokens[entry.key] = expired
            return expired
        }
        return entry.value
    }

    override suspend fun latestPasswordResetTokenCreatedAt(userId: Long): Instant? =
        passwordResetTokens.values
            .filter { it.userId == userId }
            .maxOfOrNull { it.createdAt }

    override suspend fun markPasswordResetTokenUsed(
        tokenId: Long,
        usedAt: Instant,
    ): Boolean {
        if (failNextPasswordResetTokenClaim) {
            failNextPasswordResetTokenClaim = false
            return false
        }
        val record = passwordResetTokens[tokenId] ?: return false
        if (record.used) return false
        passwordResetTokens[tokenId] = record.copy(used = true, usedAt = usedAt)
        return true
    }

    override suspend fun invalidatePasswordResetTokens(userId: Long) {
        passwordResetTokens.replaceAll { _, record ->
            if (record.userId == userId) record.copy(used = true) else record
        }
    }

    override suspend fun updatePassword(
        userId: Long,
        newPasswordHash: String,
    ) {
        val user = usersById[userId] ?: return
        usersById[userId] = user.copy(passwordHash = newPasswordHash)
    }
}
