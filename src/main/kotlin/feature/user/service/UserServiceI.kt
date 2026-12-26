/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.core.domain.validation.PasswordValidator
import com.mozgobolt.core.domain.validation.normalizeInternationalPhoneNumber
import com.mozgobolt.core.domain.validation.normalizePhoneNumber
import com.mozgobolt.core.domain.validation.validateMessengerUsername
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserEmailOutboxRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.CurrentUserProfile
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.PreparedRegistrationContactInfo
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserContactInfoPatch
import com.mozgobolt.feature.user.domain.model.UserEmailType
import com.mozgobolt.feature.user.domain.model.UserRegistrationInput
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerificationTokenRecord
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import com.mozgobolt.feature.user.domain.model.applyTo
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
internal const val VERIFICATION_RESEND_COOLDOWN_SECONDS = 60L
internal const val PASSWORD_RESET_REQUEST_COOLDOWN_SECONDS = 60L
internal val REFRESH_ROTATION_GRACE_PERIOD: Duration = 5.seconds

private fun User.toUserContactInfo(): UserContactInfo =
    UserContactInfo(
        phoneNumber = phoneNumber,
        phoneNumberVisible = phoneNumberVisible,
        whatsappNumber = whatsappNumber,
        whatsappVisible = whatsappVisible,
        viberNumber = viberNumber,
        viberVisible = viberVisible,
        messengerUsername = messengerUsername,
        messengerVisible = messengerVisible,
        version = version,
    )

private fun validateAndNormalizePatch(patch: UserContactInfoPatch): AppResult<UserContactInfoPatch, ContactInfoError> {
    if (patch.hasNullVisibility()) {
        return AppResult.Error(ContactInfoError.INVALID_CONTACT_INFO)
    }
    val phone = patch.phoneNumber.normalizeOrNull(::normalizePhoneNumber)
    val whatsapp = patch.whatsappNumber.normalizeOrNull(::normalizeInternationalPhoneNumber)
    val viber = patch.viberNumber.normalizeOrNull(::normalizeInternationalPhoneNumber)
    val isMessengerValid =
        patch.messengerUsername !is PatchField.Value ||
            validateMessengerUsername(patch.messengerUsername.value).isEmpty()
    return when {
        phone == null -> AppResult.Error(ContactInfoError.INVALID_PHONE_NUMBER)
        whatsapp == null -> AppResult.Error(ContactInfoError.INVALID_WHATSAPP_NUMBER)
        viber == null -> AppResult.Error(ContactInfoError.INVALID_VIBER_NUMBER)
        !isMessengerValid -> AppResult.Error(ContactInfoError.INVALID_MESSENGER_USERNAME)
        else -> AppResult.Success(patch.copy(phoneNumber = phone, whatsappNumber = whatsapp, viberNumber = viber))
    }
}

private fun UserContactInfoPatch.hasNullVisibility(): Boolean =
    listOf(phoneNumberVisible, whatsappVisible, viberVisible, messengerVisible).any { it is PatchField.Null }

private fun PatchField<String>.normalizeOrNull(normalize: (String) -> String?): PatchField<String>? =
    when (this) {
        PatchField.Omitted -> PatchField.Omitted
        PatchField.Null -> PatchField.Null
        is PatchField.Value -> normalize(value)?.let { PatchField.Value(it) }
    }

private fun VerificationTokenRecord.validationErrorAt(now: Instant): VerifyEmailError? =
    when {
        used -> VerifyEmailError.INVALID_TOKEN
        expiresAt.isBefore(now) -> VerifyEmailError.EXPIRED_TOKEN
        else -> null
    }

@Suppress("LongParameterList") // These collaborators are the explicit ports for one transactional user use case.
class UserServiceI(
    private val userRepository: UserRepository,
    private val passwordService: PasswordService,
    private val tokenManager: TokenManager,
    passwordValidator: PasswordValidator,
    private val emailValidator: EmailValidator,
    private val emailOutboxRepository: UserEmailOutboxRepository,
    private val appConfig: AppConfig,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
    private val revocationBus: SessionRevocationBus? = null,
    private val auditLog: SecurityAuditLog? = null,
    private val vehicleAssignmentSessionTerminator: VehicleAssignmentSessionTerminator? = null,
    private val preparedAccountOperations: PreparedAccountOperations =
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
            syncService = syncService,
            auditLog = auditLog,
            vehicleAssignmentSessionTerminator = vehicleAssignmentSessionTerminator,
        ),
) : UserService {
    private val contactInfoUpdater = UserContactInfoUpdater(userRepository, syncService, tx)

    private val loginOperations =
        UserLoginOperationsI(
            userRepository = userRepository,
            passwordService = passwordService,
            tokenManager = tokenManager,
            emailValidator = emailValidator,
            tx = tx,
            auditLog = auditLog,
        )

    override suspend fun createUser(
        password: String,
        email: String,
        name: String,
        role: UserRole,
        phoneNumber: String?,
        whatsappNumber: String?,
        viberNumber: String?,
        messengerUsername: String?,
    ): AppResult<Unit, RegisterError> {
        val preparation =
            preparedAccountOperations.prepareUserRegistration(
                input =
                    UserRegistrationInput(
                        password = password,
                        email = email,
                        name = name,
                        role = role,
                        contactInfo =
                            PreparedRegistrationContactInfo(
                                phoneNumber = phoneNumber,
                                whatsappNumber = whatsappNumber,
                                viberNumber = viberNumber,
                                messengerUsername = messengerUsername,
                            ),
                    ),
            )
        return preparation.flatMapSuspend(preparedAccountOperations::completeUserRegistration)
    }

    override suspend fun findContactInfo(userId: Long): DriverContactInfo? =
        tx.transactional {
            userRepository.findUserById(userId)?.let { user ->
                DriverContactInfo(
                    displayName = user.name,
                    phoneNumber = user.phoneNumber.takeIf { user.phoneNumberVisible },
                    whatsappNumber = user.whatsappNumber.takeIf { user.whatsappVisible },
                    viberNumber = user.viberNumber.takeIf { user.viberVisible },
                    messengerUsername = user.messengerUsername.takeIf { user.messengerVisible },
                )
            }
        }

    override suspend fun findContactInfosByIds(userIds: Collection<Long>): Map<Long, DriverContactInfo> {
        val distinctIds = userIds.toSet()
        if (distinctIds.isEmpty()) return emptyMap()
        return tx.transactional {
            userRepository.findContactInfosByIds(distinctIds)
        }
    }

    override suspend fun findCurrentUser(userId: Long): CurrentUserProfile? =
        tx.transactional {
            userRepository.findUserById(userId)?.let { user ->
                CurrentUserProfile(
                    id = user.id,
                    email = user.email,
                    name = user.name,
                    role = user.role,
                    emailVerified = user.isEmailVerified,
                    contactInfo = user.toUserContactInfo(),
                    processingRestrictionState = user.processingRestrictionState,
                    version = user.version,
                )
            }
        }

    override suspend fun updateContactInfo(
        userId: Long,
        patch: UserContactInfoPatch,
        expectedVersion: Long,
    ): AppResult<UserContactInfo, ContactInfoError> = contactInfoUpdater.update(userId, patch, expectedVersion)

    suspend fun warmUpDummyPasswordHash() {
        loginOperations.warmUpDummyPasswordHash()
    }

    override suspend fun signInUser(
        password: String,
        email: String,
    ): AppResult<AuthResponse, LoginError> = loginOperations.signInUser(password, email)

    override suspend fun refreshToken(oldRefreshToken: String): AppResult<AuthResponse, RefreshError> {
        val userId =
            tokenManager.verifyAndGetUserIdFromRefreshToken(oldRefreshToken)
                ?: return AppResult.Error(RefreshError.INVALID_CREDENTIALS)

        val candidateHashes = tokenManager.candidateTokenHashesForLookup(oldRefreshToken)

        val refreshOutcome =
            tx.transactional {
                val user =
                    userRepository.findUserByIdForUpdate(userId)
                        ?: return@transactional RefreshOutcome(AppResult.Error(RefreshError.INVALID_CREDENTIALS))

                when (val result = userRepository.validateRefreshTokenCandidates(userId, candidateHashes)) {
                    is TokenValidationResult.Valid -> {
                        RefreshOutcome(issueRotatedTokens(user, result))
                    }

                    is TokenValidationResult.AlreadyRevoked -> {
                        handleAlreadyRevokedRefreshToken(user, result)
                    }

                    is TokenValidationResult.NotFound -> {
                        RefreshOutcome(AppResult.Error(RefreshError.INVALID_CREDENTIALS))
                    }
                }
            }
        refreshOutcome.reusedFamilyId?.let { familyId -> revocationBus?.notifyFamilyRevoked(userId, familyId) }
        refreshOutcome.endedAssignment?.let { vehicleAssignmentSessionTerminator?.notifyEndedAssignments(listOf(it)) }
        return refreshOutcome.result
    }

    private suspend fun issueRotatedTokens(
        user: User,
        valid: TokenValidationResult.Valid,
    ): AppResult<AuthResponse, RefreshError> {
        val issuedAt = userRepository.currentDatabaseTime()
        val familyExpiresAt = valid.familyExpiresAt
        if (familyExpiresAt <= issuedAt) {
            return AppResult.Error(RefreshError.INVALID_CREDENTIALS)
        }
        val refreshToken =
            tokenManager.generateRefreshToken(
                userId = user.id,
                issuedAt = issuedAt,
                familyExpiresAt = familyExpiresAt,
            )

        val newTokenId =
            userRepository.saveRefreshToken(
                userId = user.id,
                token = tokenManager.hashTokenForStorage(refreshToken.token),
                familyId = valid.familyId,
                tokenExpiresAt = refreshToken.expiresAt,
                familyExpiresAt = familyExpiresAt,
            )
        userRepository.markRefreshTokenRotated(
            tokenId = valid.tokenId,
            rotatedToTokenId = newTokenId,
            rotatedAt = issuedAt,
        )
        val accessToken =
            tokenManager.generateAccessToken(
                userId = user.id,
                role = user.role.name,
                familyId = valid.familyId,
                issuedAt = issuedAt,
            )

        return AppResult.Success(
            AuthResponse(accessToken = accessToken, refreshToken = refreshToken.token),
        )
    }

    private suspend fun handleAlreadyRevokedRefreshToken(
        user: User,
        alreadyRevoked: TokenValidationResult.AlreadyRevoked,
    ): RefreshOutcome {
        val databaseNow = userRepository.currentDatabaseTime()
        if (isWithinRotationGraceWindow(alreadyRevoked, databaseNow)) {
            logger.info {
                "Concurrent refresh detected within rotation grace period for user ${user.id}."
            }
            return RefreshOutcome(result = AppResult.Error(RefreshError.REFRESH_ALREADY_ROTATED))
        }
        logger.warn {
            "Refresh token reuse detected for user ${user.id}. " +
                "Revoking the token family — possible token theft."
        }
        userRepository.revokeTokenFamily(alreadyRevoked.familyId)
        val endedAssignment =
            vehicleAssignmentSessionTerminator?.endActiveAssignmentForSession(user.id, alreadyRevoked.familyId)
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = databaseNow,
                eventType = SecurityAuditEventType.TOKEN_REFRESH_REUSE_DETECTED,
                outcome = SecurityAuditOutcome.DENIED,
                actorUserId = user.id,
                actorRole = user.role.name,
                sessionId = alreadyRevoked.familyId,
                targetType = "USER",
                targetId = user.id.toString(),
                reasonCode = "TOKEN_REUSE_DETECTED",
            ),
        )
        return RefreshOutcome(
            result = AppResult.Error(RefreshError.TOKEN_REUSE_DETECTED),
            reusedFamilyId = alreadyRevoked.familyId,
            endedAssignment = endedAssignment,
        )
    }

    private suspend fun isWithinRotationGraceWindow(
        alreadyRevoked: TokenValidationResult.AlreadyRevoked,
        databaseNow: Instant,
    ): Boolean {
        val rotatedAt = alreadyRevoked.rotatedAt ?: return false
        val rotatedToTokenId = alreadyRevoked.rotatedToTokenId ?: return false
        val graceDeadline = rotatedAt.plus(REFRESH_ROTATION_GRACE_PERIOD.toJavaDuration())
        return databaseNow.isBefore(graceDeadline) &&
            userRepository.isRefreshTokenActive(rotatedToTokenId, databaseNow)
    }

    override suspend fun verifyEmail(token: String): AppResult<Unit, VerifyEmailError> {
        val candidateHashes = tokenManager.candidateTokenHashesForLookup(token)
        return tx.transactional {
            val record =
                userRepository.findVerificationTokenCandidates(candidateHashes)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)

            record.validationErrorAt(userRepository.currentDatabaseTime())?.let {
                return@transactional AppResult.Error(it)
            }

            val user =
                userRepository.findUserByIdForUpdate(record.userId)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)
            val currentRecord =
                userRepository.findVerificationToken(record.token)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)

            currentRecord.validationErrorAt(userRepository.currentDatabaseTime())?.let {
                return@transactional AppResult.Error(it)
            }

            if (user.isEmailVerified) {
                return@transactional AppResult.Error(VerifyEmailError.ALREADY_VERIFIED)
            }

            if (!userRepository.markTokenUsed(currentRecord.id)) {
                return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)
            }

            completeEmailVerification(user)
            AppResult.Success(Unit)
        }
    }

    private suspend fun completeEmailVerification(user: User) {
        val verifiedAt = userRepository.currentDatabaseTime()
        userRepository.markEmailVerified(user.id)
        userRepository.invalidateVerificationTokens(user.id)
        emailOutboxRepository.cancelPending(user.id, UserEmailType.VERIFICATION)
        syncService.recordChange(
            userId = user.id,
            entityType = SyncEntityType.USER_PROFILE,
            entityId = user.id,
            operation = SyncOperation.UPSERT,
        )
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = verifiedAt,
                eventType = SecurityAuditEventType.EMAIL_VERIFICATION_COMPLETED,
                outcome = SecurityAuditOutcome.SUCCEEDED,
                actorUserId = user.id,
                actorRole = user.role.name,
                targetType = "USER",
                targetId = user.id.toString(),
                changedFields = listOf("is_email_verified"),
            ),
        )
        logger.info { "Email verified for user ${user.id}" }
    }

    override suspend fun resendVerificationEmail(userId: Long): AppResult<Unit, VerifyEmailError> =
        tx.transactional {
            val user =
                userRepository.findUserByIdForUpdate(userId)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)
            if (user.isEmailVerified) {
                AppResult.Error(VerifyEmailError.ALREADY_VERIFIED)
            } else {
                enqueueVerificationResendIfAllowed(userId)
            }
        }

    private suspend fun enqueueVerificationResendIfAllowed(userId: Long): AppResult<Unit, VerifyEmailError> {
        val databaseNow = userRepository.currentDatabaseTime()
        val latestCreatedAt = userRepository.latestVerificationTokenCreatedAt(userId)
        val isCooldownActive =
            latestCreatedAt != null &&
                latestCreatedAt.plusSeconds(VERIFICATION_RESEND_COOLDOWN_SECONDS).isAfter(databaseNow)
        if (isCooldownActive) {
            return AppResult.Error(VerifyEmailError.COOLDOWN_ACTIVE)
        }

        val verificationToken = SecureTokenGenerator.generate()
        val expiresAt =
            databaseNow.plus(
                appConfig.email.verificationTokenExpirationHours,
                ChronoUnit.HOURS,
            )
        val tokenHash = tokenManager.hashTokenForStorage(verificationToken)

        userRepository.invalidateVerificationTokens(userId)
        emailOutboxRepository.cancelPending(userId, UserEmailType.VERIFICATION)
        userRepository.createVerificationToken(userId, tokenHash, expiresAt)
        emailOutboxRepository.enqueue(
            userId = userId,
            type = UserEmailType.VERIFICATION,
            tokenHash = tokenHash,
            rawToken = verificationToken,
            expiresAt = expiresAt,
        )
        return AppResult.Success(Unit)
    }

    override suspend fun requestPasswordReset(email: String) {
        val normalizedEmail = emailValidator.normalize(email)
        val resetToken = SecureTokenGenerator.generate()
        val tokenHash = tokenManager.hashTokenForStorage(resetToken)
        tx.transactional {
            val foundUser = userRepository.findUser(normalizedEmail) ?: return@transactional
            val user = userRepository.findUserByIdForUpdate(foundUser.id) ?: return@transactional
            val databaseNow = userRepository.currentDatabaseTime()
            val latestCreatedAt = userRepository.latestPasswordResetTokenCreatedAt(user.id)
            val isCooldownActive =
                latestCreatedAt != null &&
                    latestCreatedAt.plusSeconds(PASSWORD_RESET_REQUEST_COOLDOWN_SECONDS).isAfter(databaseNow)
            if (isCooldownActive) return@transactional

            val expiresAt =
                databaseNow.plus(appConfig.email.resetTokenExpirationMinutes, ChronoUnit.MINUTES)
            userRepository.invalidatePasswordResetTokens(user.id)
            emailOutboxRepository.cancelPending(user.id, UserEmailType.PASSWORD_RESET)
            userRepository.createPasswordResetToken(user.id, tokenHash, expiresAt)
            emailOutboxRepository.enqueue(
                userId = user.id,
                type = UserEmailType.PASSWORD_RESET,
                tokenHash = tokenHash,
                rawToken = resetToken,
                expiresAt = expiresAt,
            )
            auditLog?.appendInCurrentTransaction(
                SecurityAuditEntry(
                    occurredAt = databaseNow,
                    eventType = SecurityAuditEventType.PASSWORD_RESET_REQUESTED,
                    outcome = SecurityAuditOutcome.SUCCEEDED,
                    actorUserId = user.id,
                    actorRole = user.role.name,
                    targetType = "USER",
                    targetId = user.id.toString(),
                ),
            )
        }
    }

    override suspend fun validatePasswordResetToken(token: String): AppResult<String, PasswordResetError> {
        val candidateHashes = tokenManager.candidateTokenHashesForLookup(token)
        val recordAndNow =
            tx.transactional {
                val record =
                    userRepository.findPasswordResetToken(candidateHashes)
                        ?: return@transactional null
                record to userRepository.currentDatabaseTime()
            }
        if (recordAndNow == null) return AppResult.Error(PasswordResetError.INVALID_TOKEN)
        val (record, now) = recordAndNow

        val validationError = record.validationErrorAt(now)
        if (validationError != null) return AppResult.Error(validationError)

        val user =
            tx.transactional { userRepository.findUserById(record.userId) }
        return if (user == null) {
            AppResult.Error(PasswordResetError.USER_NOT_FOUND)
        } else {
            AppResult.Success(user.email)
        }
    }

    override suspend fun confirmPasswordReset(
        token: String,
        newPassword: String,
    ): AppResult<Unit, PasswordResetError> =
        preparedAccountOperations
            .preparePasswordReset(token, newPassword)
            .flatMapSuspend(preparedAccountOperations::completePasswordReset)
}

private data class RefreshOutcome(
    val result: AppResult<AuthResponse, RefreshError>,
    val reusedFamilyId: String? = null,
    val endedAssignment: VehicleAssignment? = null,
)

private class UserContactInfoUpdater(
    private val userRepository: UserRepository,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
) {
    suspend fun update(
        userId: Long,
        patch: UserContactInfoPatch,
        expectedVersion: Long,
    ): AppResult<UserContactInfo, ContactInfoError> =
        validateAndNormalizePatch(patch).flatMapSuspend { normalizedPatch ->
            applyNormalizedPatch(userId, normalizedPatch, expectedVersion)
        }

    private suspend fun applyNormalizedPatch(
        userId: Long,
        normalizedPatch: UserContactInfoPatch,
        expectedVersion: Long,
    ): AppResult<UserContactInfo, ContactInfoError> =
        tx.transactional {
            val currentUser =
                userRepository.findUserByIdForUpdate(userId)
                    ?: return@transactional AppResult.Error(ContactInfoError.USER_NOT_FOUND)
            if (currentUser.version != expectedVersion) {
                return@transactional AppResult.Error(ContactInfoError.PRECONDITION_FAILED)
            }
            val currentContactInfo = currentUser.toUserContactInfo()
            val merged = normalizedPatch.applyTo(currentContactInfo)
            if (currentContactInfo == merged) {
                return@transactional AppResult.Success(currentContactInfo)
            }

            persistContactInfoChange(userId, merged, expectedVersion)
        }

    private suspend fun persistContactInfoChange(
        userId: Long,
        merged: UserContactInfo,
        expectedVersion: Long,
    ): AppResult<UserContactInfo, ContactInfoError> {
        val isUpdated =
            userRepository.updateContactInfo(
                userId = userId,
                contactInfo = merged,
                expectedVersion = expectedVersion,
            )
        if (!isUpdated) {
            return AppResult.Error(ContactInfoError.PRECONDITION_FAILED)
        }
        syncService.recordChange(
            userId = userId,
            entityType = SyncEntityType.USER_PROFILE,
            entityId = userId,
            operation = SyncOperation.UPSERT,
        )
        return AppResult.Success(merged.copy(version = expectedVersion + 1L))
    }
}

private suspend fun UserRepository.validateRefreshTokenCandidates(
    userId: Long,
    candidateHashes: List<String>,
): TokenValidationResult =
    if (candidateHashes.size == 1) {
        validateAndRevokeRefreshToken(userId, candidateHashes.single())
    } else {
        validateAndRevokeRefreshToken(userId, candidateHashes)
    }

private suspend fun UserRepository.findVerificationTokenCandidates(
    candidateHashes: List<String>,
): VerificationTokenRecord? =
    if (candidateHashes.size == 1) {
        findVerificationToken(candidateHashes.single())
    } else {
        findVerificationToken(candidateHashes)
    }
