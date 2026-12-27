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
import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.core.domain.validation.PasswordValidationError
import com.mozgobolt.core.domain.validation.PasswordValidator
import com.mozgobolt.core.domain.validation.normalizeInternationalPhoneNumber
import com.mozgobolt.core.domain.validation.normalizePhoneNumber
import com.mozgobolt.core.domain.validation.validateDisplayName
import com.mozgobolt.core.domain.validation.validateMessengerUsername
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserEmailOutboxRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.PasswordResetToken
import com.mozgobolt.feature.user.domain.model.PreparedPasswordReset
import com.mozgobolt.feature.user.domain.model.PreparedRegistrationContactInfo
import com.mozgobolt.feature.user.domain.model.PreparedUserRegistration
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserEmailType
import com.mozgobolt.feature.user.domain.model.UserRegistrationInput
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import java.time.temporal.ChronoUnit

private val logger = KotlinLogging.logger {}

private fun PasswordValidationError.toRegisterError(): RegisterError =
    when (this) {
        PasswordValidationError.INVALID -> RegisterError.WEAK_PASSWORD
        PasswordValidationError.BREACH_CHECK_UNAVAILABLE -> RegisterError.PASSWORD_CHECK_UNAVAILABLE
    }

private fun PasswordValidationError.toPasswordResetError(): PasswordResetError =
    when (this) {
        PasswordValidationError.INVALID -> PasswordResetError.WEAK_PASSWORD
        PasswordValidationError.BREACH_CHECK_UNAVAILABLE -> PasswordResetError.PASSWORD_CHECK_UNAVAILABLE
    }

internal fun PasswordResetToken.validationErrorAt(now: Instant): PasswordResetError? =
    when {
        used -> PasswordResetError.INVALID_TOKEN
        expiresAt.isBefore(now) -> PasswordResetError.EXPIRED_TOKEN
        else -> null
    }

@Suppress("LongParameterList") // These collaborators form the credential preparation and commit boundary.
internal class PreparedAccountOperationsI(
    private val userRepository: UserRepository,
    private val passwordService: PasswordService,
    private val tokenManager: TokenManager,
    private val passwordValidator: PasswordValidator,
    private val emailValidator: EmailValidator,
    private val emailOutboxRepository: UserEmailOutboxRepository,
    private val appConfig: AppConfig,
    private val tx: TransactionalRunner,
    private val revocationBus: SessionRevocationBus? = null,
    private val deviceInstallationRepository: DeviceInstallationRepository? = null,
    private val syncService: SyncService? = null,
    private val auditLog: SecurityAuditLog? = null,
    private val vehicleAssignmentSessionTerminator: VehicleAssignmentSessionTerminator? = null,
) : PreparedAccountOperations {
    override suspend fun prepareUserRegistration(
        input: UserRegistrationInput,
    ): AppResult<PreparedUserRegistration, RegisterError> {
        val normalizedEmail = emailValidator.normalize(input.email)
        val contactInfo =
            when (val result = validateRegistrationContactInfo(input, normalizedEmail)) {
                is AppResult.Error -> return result
                is AppResult.Success -> result.data
            }

        val passwordError =
            if (PasswordPolicy.containsContextTerm(input.password, normalizedEmail, input.name)) {
                RegisterError.WEAK_PASSWORD
            } else {
                passwordValidator.validate(input.password).fold(
                    onSuccess = { null },
                    onError = { error -> error.toRegisterError() },
                )
            }
        if (passwordError != null) return AppResult.Error(passwordError)

        return AppResult.Success(
            PreparedUserRegistration(
                email = normalizedEmail,
                passwordHash = passwordService.hashPassword(input.password),
                name = input.name,
                role = input.role,
                contactInfo = contactInfo,
            ),
        )
    }

    private fun validateRegistrationContactInfo(
        input: UserRegistrationInput,
        normalizedEmail: String,
    ): AppResult<PreparedRegistrationContactInfo, RegisterError> {
        if (!emailValidator.isValid(normalizedEmail)) return AppResult.Error(RegisterError.INVALID_EMAIL)
        if (validateDisplayName(input.name, DISPLAY_NAME_MAX_LENGTH).isNotEmpty()) {
            return AppResult.Error(RegisterError.INVALID_NAME)
        }
        val normalizedPhone = input.contactInfo.phoneNumber?.let(::normalizePhoneNumber)
        val normalizedWhatsapp = input.contactInfo.whatsappNumber?.let(::normalizeInternationalPhoneNumber)
        val normalizedViber = input.contactInfo.viberNumber?.let(::normalizeInternationalPhoneNumber)
        val hasInvalidPhone =
            (input.contactInfo.phoneNumber != null && normalizedPhone == null) ||
                (input.contactInfo.whatsappNumber != null && normalizedWhatsapp == null) ||
                (input.contactInfo.viberNumber != null && normalizedViber == null)
        return when {
            hasInvalidPhone -> {
                AppResult.Error(RegisterError.INVALID_PHONE_NUMBER)
            }

            validateMessengerUsername(input.contactInfo.messengerUsername).isNotEmpty() -> {
                AppResult.Error(RegisterError.INVALID_MESSENGER_USERNAME)
            }

            else -> {
                AppResult.Success(
                    PreparedRegistrationContactInfo(
                        phoneNumber = normalizedPhone,
                        whatsappNumber = normalizedWhatsapp,
                        viberNumber = normalizedViber,
                        messengerUsername = input.contactInfo.messengerUsername,
                    ),
                )
            }
        }
    }

    override suspend fun completeUserRegistration(prepared: PreparedUserRegistration): AppResult<Unit, RegisterError> {
        val wasRegistered =
            tx.transactional {
                val newUser =
                    userRepository.createUser(
                        email = prepared.email,
                        password = prepared.passwordHash,
                        name = prepared.name,
                        role = prepared.role,
                        phoneNumber = prepared.contactInfo.phoneNumber,
                        whatsappNumber = prepared.contactInfo.whatsappNumber,
                        viberNumber = prepared.contactInfo.viberNumber,
                        messengerUsername = prepared.contactInfo.messengerUsername,
                    ) ?: return@transactional false

                val verificationToken = SecureTokenGenerator.generate()
                val expiresAt =
                    userRepository
                        .currentDatabaseTime()
                        .plus(appConfig.email.verificationTokenExpirationHours, ChronoUnit.HOURS)
                val tokenHash = tokenManager.hashTokenForStorage(verificationToken)
                userRepository.createVerificationToken(newUser.id, tokenHash, expiresAt)
                emailOutboxRepository.enqueue(
                    userId = newUser.id,
                    type = UserEmailType.VERIFICATION,
                    tokenHash = tokenHash,
                    rawToken = verificationToken,
                    expiresAt = expiresAt,
                )
                true
            }
        return if (wasRegistered) {
            AppResult.Success(Unit)
        } else {
            AppResult.Error(RegisterError.ALREADY_EXISTS)
        }
    }

    override suspend fun preparePasswordReset(
        token: String,
        newPassword: String,
    ): AppResult<PreparedPasswordReset, PasswordResetError> {
        val candidateHashes = tokenManager.candidateTokenHashesForLookup(token)
        val (record, now) =
            tx.transactional {
                val found =
                    userRepository.findPasswordResetToken(candidateHashes)
                        ?: return@transactional null
                found to userRepository.currentDatabaseTime()
            } ?: return AppResult.Error(PasswordResetError.INVALID_TOKEN)

        val validationError =
            record.validationErrorAt(now)
                ?: passwordValidator.validate(newPassword).fold(
                    onSuccess = { null },
                    onError = { error -> error.toPasswordResetError() },
                )
        if (validationError != null) return AppResult.Error(validationError)

        return findCurrentPasswordResetUser(record.token, record.userId).flatMapSuspend { user ->
            if (
                PasswordPolicy.containsContextTerm(
                    password = newPassword,
                    email = user.email,
                    displayName = user.name,
                )
            ) {
                AppResult.Error(PasswordResetError.WEAK_PASSWORD)
            } else {
                val prepared =
                    if (passwordService.verifyPassword(password = newPassword, hash = user.passwordHash)) {
                        PreparedPasswordReset.SameAsOld(
                            userId = record.userId,
                            hashedToken = record.token,
                            expectedPasswordHash = user.passwordHash,
                        )
                    } else {
                        PreparedPasswordReset.NewPassword(
                            userId = record.userId,
                            hashedToken = record.token,
                            expectedPasswordHash = user.passwordHash,
                            newPasswordHash = passwordService.hashPassword(newPassword),
                        )
                    }
                AppResult.Success(prepared)
            }
        }
    }

    override suspend fun completePasswordReset(prepared: PreparedPasswordReset): AppResult<Unit, PasswordResetError> {
        val outcome =
            tx.transactional {
                val user =
                    userRepository.findUserByIdForUpdate(prepared.userId)
                        ?: return@transactional PasswordResetOutcome(AppResult.Error(PasswordResetError.USER_NOT_FOUND))

                val currentRecord =
                    userRepository.findPasswordResetToken(prepared.hashedToken)
                        ?: return@transactional PasswordResetOutcome(AppResult.Error(PasswordResetError.INVALID_TOKEN))
                val databaseNow = userRepository.currentDatabaseTime()
                currentRecord.validationErrorAt(databaseNow)?.let {
                    return@transactional PasswordResetOutcome(AppResult.Error(it))
                }

                if (user.passwordHash != prepared.expectedPasswordHash) {
                    return@transactional PasswordResetOutcome(AppResult.Error(PasswordResetError.INVALID_TOKEN))
                }
                val newPasswordReset =
                    when (prepared) {
                        is PreparedPasswordReset.SameAsOld -> {
                            return@transactional PasswordResetOutcome(AppResult.Error(PasswordResetError.SAME_AS_OLD))
                        }

                        is PreparedPasswordReset.NewPassword -> {
                            prepared
                        }
                    }

                val usedAt = userRepository.currentDatabaseTime()
                currentRecord.validationErrorAt(usedAt)?.let {
                    return@transactional PasswordResetOutcome(AppResult.Error(it))
                }
                if (!userRepository.markPasswordResetTokenUsed(currentRecord.id, usedAt)) {
                    return@transactional PasswordResetOutcome(AppResult.Error(PasswordResetError.INVALID_TOKEN))
                }

                val terminatedAssignment =
                    applyCompletedPasswordReset(user, newPasswordReset.newPasswordHash, usedAt)
                PasswordResetOutcome(AppResult.Success(Unit), endedAssignment = terminatedAssignment)
            }
        if (outcome.result is AppResult.Success) {
            revocationBus?.notifyUserRevoked(prepared.userId)
            outcome.endedAssignment?.let { vehicleAssignmentSessionTerminator?.notifyEndedAssignments(listOf(it)) }
        }
        return outcome.result
    }

    private suspend fun applyCompletedPasswordReset(
        user: User,
        newPasswordHash: String,
        completedAt: Instant,
    ): VehicleAssignment? {
        userRepository.updatePassword(user.id, newPasswordHash)
        if (!user.isEmailVerified) {
            userRepository.markEmailVerified(user.id)
            syncService?.recordChange(
                userId = user.id,
                entityType = SyncEntityType.USER_PROFILE,
                entityId = user.id,
                operation = SyncOperation.UPSERT,
            )
            auditLog?.appendInCurrentTransaction(
                SecurityAuditEntry(
                    occurredAt = completedAt,
                    eventType = SecurityAuditEventType.EMAIL_VERIFICATION_COMPLETED,
                    outcome = SecurityAuditOutcome.SUCCEEDED,
                    actorUserId = user.id,
                    actorRole = user.role.name,
                    targetType = "USER",
                    targetId = user.id.toString(),
                    changedFields = listOf("is_email_verified"),
                    reasonCode = "PASSWORD_RESET",
                ),
            )
        }
        userRepository.invalidateVerificationTokens(user.id)
        emailOutboxRepository.cancelPending(user.id, UserEmailType.VERIFICATION)
        userRepository.resetFailedLogins(user.id)
        userRepository.invalidatePasswordResetTokens(user.id)
        emailOutboxRepository.cancelPending(user.id, UserEmailType.PASSWORD_RESET)
        userRepository.revokeAllTokensForUser(user.id)
        deviceInstallationRepository?.deleteAllForUser(user.id)
        val endedAssignment = vehicleAssignmentSessionTerminator?.endActiveAssignmentForVendor(user.id)
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = completedAt,
                eventType = SecurityAuditEventType.PASSWORD_RESET_COMPLETED,
                outcome = SecurityAuditOutcome.SUCCEEDED,
                actorUserId = user.id,
                actorRole = user.role.name,
                targetType = "USER",
                targetId = user.id.toString(),
                changedFields = listOf("password_hash"),
            ),
        )
        logger.info { "Password reset completed for user ${user.id}" }
        return endedAssignment
    }

    private suspend fun findCurrentPasswordResetUser(
        hashedToken: String,
        userId: Long,
    ): AppResult<User, PasswordResetError> =
        tx.transactional {
            val currentRecord =
                userRepository.findPasswordResetToken(hashedToken)
                    ?: return@transactional AppResult.Error(PasswordResetError.INVALID_TOKEN)
            if (currentRecord.userId != userId) {
                return@transactional AppResult.Error(PasswordResetError.INVALID_TOKEN)
            }
            currentRecord.validationErrorAt(userRepository.currentDatabaseTime())?.let {
                return@transactional AppResult.Error(it)
            }

            val user =
                userRepository.findUserById(userId)
                    ?: return@transactional AppResult.Error(PasswordResetError.USER_NOT_FOUND)
            AppResult.Success(user)
        }
}

private data class PasswordResetOutcome(
    val result: AppResult<Unit, PasswordResetError>,
    val endedAssignment: VehicleAssignment? = null,
)
