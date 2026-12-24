/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditLog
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
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import java.time.temporal.ChronoUnit

private val logger = KotlinLogging.logger {}
internal const val VERIFICATION_RESEND_COOLDOWN_SECONDS = 60L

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
        ),
    private val auditLog: SecurityAuditLog? = null,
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
        return preparation.foldSuspend(
            onSuccess = preparedAccountOperations::completeUserRegistration,
            onError = { AppResult.Error(it) },
        )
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
            validateAndNormalizePatch(patch).foldSuspend(
                onError = { error -> AppResult.Error(error) },
                onSuccess = { normalizedPatch -> applyNormalizedPatch(userId, normalizedPatch, expectedVersion) },
            )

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

        val hashedOldToken = tokenManager.hashTokenForStorage(oldRefreshToken)

        val (outcome, reusedFamilyId) =
            tx.transactional {
                val user =
                    userRepository.findUserByIdForUpdate(userId)
                        ?: return@transactional AppResult.Error(RefreshError.INVALID_CREDENTIALS) to null

                when (val result = userRepository.validateAndRevokeRefreshToken(userId, hashedOldToken)) {
                    is TokenValidationResult.Valid -> {
                        val issuedAt = userRepository.currentDatabaseTime()
                        val familyExpiresAt = result.familyExpiresAt
                        if (familyExpiresAt <= issuedAt) {
                            return@transactional AppResult.Error(RefreshError.INVALID_CREDENTIALS) to null
                        }
                        val refreshToken =
                            tokenManager.generateRefreshToken(
                                userId = user.id,
                                issuedAt = issuedAt,
                                familyExpiresAt = familyExpiresAt,
                            )

                        userRepository.saveRefreshToken(
                            userId = user.id,
                            token = tokenManager.hashTokenForStorage(refreshToken.token),
                            familyId = result.familyId,
                            tokenExpiresAt = refreshToken.expiresAt,
                            familyExpiresAt = familyExpiresAt,
                        )
                        val accessToken =
                            tokenManager.generateAccessToken(
                                userId = user.id,
                                role = user.role.name,
                                familyId = result.familyId,
                                issuedAt = issuedAt,
                            )

                        AppResult.Success(
                            AuthResponse(accessToken = accessToken, refreshToken = refreshToken.token),
                        ) to null
                    }

                    is TokenValidationResult.AlreadyRevoked -> {
                        logger.warn {
                            "Refresh token reuse detected for user $userId. " +
                                "Revoking the token family — possible token theft."
                        }
                        userRepository.revokeTokenFamily(result.familyId)
                        AppResult.Error(RefreshError.TOKEN_REUSE_DETECTED) to result.familyId
                    }

                    is TokenValidationResult.NotFound -> {
                        AppResult.Error(RefreshError.INVALID_CREDENTIALS) to null
                    }
                }
            }
        reusedFamilyId?.let { familyId -> revocationBus?.notifyFamilyRevoked(userId, familyId) }
        return outcome
    }

    override suspend fun verifyEmail(token: String): AppResult<Unit, VerifyEmailError> {
        val hashedToken = tokenManager.hashTokenForStorage(token)
        return tx.transactional {
            val record =
                userRepository.findVerificationToken(hashedToken)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)

            record.validationErrorAt(userRepository.currentDatabaseTime())?.let {
                return@transactional AppResult.Error(it)
            }

            val user =
                userRepository.findUserByIdForUpdate(record.userId)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)
            val currentRecord =
                userRepository.findVerificationToken(hashedToken)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)

            currentRecord.validationErrorAt(userRepository.currentDatabaseTime())?.let {
                return@transactional AppResult.Error(it)
            }

            if (user.isEmailVerified) {
                return@transactional AppResult.Error(VerifyEmailError.ALREADY_VERIFIED)
            }

            val wasClaimed = userRepository.markTokenUsed(currentRecord.id)
            if (!wasClaimed) {
                return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)
            }

            userRepository.markEmailVerified(user.id)
            userRepository.invalidateVerificationTokens(user.id)
            emailOutboxRepository.cancelPending(user.id, UserEmailType.VERIFICATION)
            syncService.recordChange(
                userId = user.id,
                entityType = SyncEntityType.USER_PROFILE,
                entityId = user.id,
                operation = SyncOperation.UPSERT,
            )

            logger.info { "Email verified for user ${user.id}" }
            AppResult.Success(Unit)
        }
    }

    @Suppress("ReturnCount")
    override suspend fun resendVerificationEmail(userId: Long): AppResult<Unit, VerifyEmailError> =
        tx.transactional {
            val user =
                userRepository.findUserByIdForUpdate(userId)
                    ?: return@transactional AppResult.Error(VerifyEmailError.INVALID_TOKEN)
            if (user.isEmailVerified) {
                return@transactional AppResult.Error(VerifyEmailError.ALREADY_VERIFIED)
            }

            val databaseNow = userRepository.currentDatabaseTime()
            val latestCreatedAt = userRepository.latestVerificationTokenCreatedAt(userId)
            val isCooldownActive =
                latestCreatedAt != null &&
                    latestCreatedAt.plusSeconds(VERIFICATION_RESEND_COOLDOWN_SECONDS).isAfter(databaseNow)
            if (isCooldownActive) {
                return@transactional AppResult.Error(VerifyEmailError.COOLDOWN_ACTIVE)
            }

            val verificationToken = SecureTokenGenerator.generate()
            val expiresAt =
                databaseNow.plus(appConfig.email.verificationTokenExpirationHours, ChronoUnit.HOURS)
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

            AppResult.Success(Unit)
        }

    override suspend fun requestPasswordReset(email: String) {
        val normalizedEmail = emailValidator.normalize(email)
        val resetToken = SecureTokenGenerator.generate()
        val tokenHash = tokenManager.hashTokenForStorage(resetToken)
        tx.transactional {
            val foundUser = userRepository.findUser(normalizedEmail) ?: return@transactional
            val user = userRepository.findUserByIdForUpdate(foundUser.id) ?: return@transactional
            val databaseNow = userRepository.currentDatabaseTime()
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
        }
    }

    override suspend fun validatePasswordResetToken(token: String): AppResult<String, PasswordResetError> {
        val hashedToken = tokenManager.hashTokenForStorage(token)
        val recordAndNow =
            tx.transactional {
                val record =
                    userRepository.findPasswordResetToken(hashedToken)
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

    @Suppress("ReturnCount")
    override suspend fun confirmPasswordReset(
        token: String,
        newPassword: String,
    ): AppResult<Unit, PasswordResetError> =
        preparedAccountOperations.preparePasswordReset(token, newPassword).foldSuspend(
            onSuccess = preparedAccountOperations::completePasswordReset,
            onError = { AppResult.Error(it) },
        )
}
