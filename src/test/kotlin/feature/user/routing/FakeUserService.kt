/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.CurrentUserProfile
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.PreparedPasswordReset
import com.mozgobolt.feature.user.domain.model.PreparedRegistrationContactInfo
import com.mozgobolt.feature.user.domain.model.PreparedUserRegistration
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserContactInfoPatch
import com.mozgobolt.feature.user.domain.model.UserRegistrationInput
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerifyEmailError

class FakeUserService :
    UserService,
    PreparedAccountOperations {
    data class CreateUserCall(
        val password: String,
        val email: String,
        val name: String,
        val role: UserRole,
        val phoneNumber: String?,
        val whatsappNumber: String?,
        val viberNumber: String?,
        val messengerUsername: String?,
    )

    var createUserResult: AppResult<Unit, RegisterError> = AppResult.Success(Unit)
    var lastCreateUserCall: CreateUserCall? = null
        private set
    var createUserCallCount: Int = 0
        private set

    var findContactInfoResult: DriverContactInfo? = null
    val findContactInfoCalls = mutableListOf<Long>()

    var findContactInfosByIdsResult: Map<Long, DriverContactInfo> = emptyMap()
    val findContactInfosByIdsCalls = mutableListOf<Set<Long>>()

    var findCurrentUserResult: CurrentUserProfile? = null
    val findCurrentUserCalls = mutableListOf<Long>()

    data class UpdateContactInfoCall(
        val userId: Long,
        val patch: UserContactInfoPatch,
        val expectedVersion: Long,
    )

    var updateContactInfoResult: AppResult<UserContactInfo, ContactInfoError> =
        AppResult.Success(
            UserContactInfo(
                phoneNumber = null,
                phoneNumberVisible = true,
                whatsappNumber = null,
                whatsappVisible = true,
                viberNumber = null,
                viberVisible = true,
                messengerUsername = null,
                messengerVisible = true,
            ),
        )
    var lastUpdateContactInfoCall: UpdateContactInfoCall? = null
        private set

    var signInCallCount: Int = 0
        private set

    val refreshTokenCalls = mutableListOf<String>()

    var signInResult: AppResult<AuthResponse, LoginError> =
        AppResult.Success(AuthResponse(accessToken = "fake-access", refreshToken = "fake-refresh"))

    var refreshTokenResult: AppResult<AuthResponse, RefreshError> =
        AppResult.Success(AuthResponse(accessToken = "fake-access-2", refreshToken = "fake-refresh-2"))

    var verifyEmailResult: AppResult<Unit, VerifyEmailError> = AppResult.Success(Unit)
    var lastVerifyEmailToken: String? = null
        private set

    var resendVerificationEmailResult: AppResult<Unit, VerifyEmailError> = AppResult.Success(Unit)
    val resendVerificationEmailCalls = mutableListOf<Long>()

    val requestPasswordResetCalls = mutableListOf<String>()

    var validatePasswordResetTokenResult: AppResult<String, PasswordResetError> =
        AppResult.Success("user@example.com")
    val validatePasswordResetTokenCalls = mutableListOf<String>()

    var confirmPasswordResetResult: AppResult<Unit, PasswordResetError> = AppResult.Success(Unit)
    var confirmPasswordResetCallCount: Int = 0
        private set

    data class ConfirmPasswordResetCall(
        val token: String,
        val newPassword: String,
    )

    var lastConfirmPasswordResetCall: ConfirmPasswordResetCall? = null
        private set

    override suspend fun createUser(
        password: String,
        email: String,
        name: String,
        role: UserRole,
        phoneNumber: String?,
        whatsappNumber: String?,
        viberNumber: String?,
        messengerUsername: String?,
    ): AppResult<Unit, RegisterError> =
        prepareUserRegistration(
            UserRegistrationInput(
                password,
                email,
                name,
                role,
                PreparedRegistrationContactInfo(phoneNumber, whatsappNumber, viberNumber, messengerUsername),
            ),
        ).foldSuspend(
            onSuccess = ::completeUserRegistration,
            onError = { AppResult.Error(it) },
        )

    override suspend fun prepareUserRegistration(
        input: UserRegistrationInput,
    ): AppResult<PreparedUserRegistration, RegisterError> {
        createUserCallCount++
        lastCreateUserCall =
            CreateUserCall(
                input.password,
                input.email,
                input.name,
                input.role,
                input.contactInfo.phoneNumber,
                input.contactInfo.whatsappNumber,
                input.contactInfo.viberNumber,
                input.contactInfo.messengerUsername,
            )
        return createUserResult.fold(
            onSuccess = {
                AppResult.Success(
                    PreparedUserRegistration(
                        email = input.email,
                        passwordHash = "prepared-password-hash",
                        name = input.name,
                        role = input.role,
                        contactInfo = input.contactInfo,
                    ),
                )
            },
            onError = { AppResult.Error(it) },
        )
    }

    override suspend fun completeUserRegistration(prepared: PreparedUserRegistration): AppResult<Unit, RegisterError> =
        createUserResult

    override suspend fun findContactInfo(userId: Long): DriverContactInfo? {
        findContactInfoCalls += userId
        return findContactInfoResult
    }

    override suspend fun findContactInfosByIds(userIds: Collection<Long>): Map<Long, DriverContactInfo> {
        findContactInfosByIdsCalls += userIds.toSet()
        val distinctIds = userIds.toSet()
        if (distinctIds.isEmpty()) return emptyMap()
        return findContactInfosByIdsResult.filterKeys { it in distinctIds }
    }

    override suspend fun findCurrentUser(userId: Long): CurrentUserProfile? {
        findCurrentUserCalls += userId
        return findCurrentUserResult
    }

    override suspend fun updateContactInfo(
        userId: Long,
        patch: UserContactInfoPatch,
        expectedVersion: Long,
    ): AppResult<UserContactInfo, ContactInfoError> {
        lastUpdateContactInfoCall = UpdateContactInfoCall(userId, patch, expectedVersion)
        return updateContactInfoResult
    }

    override suspend fun signInUser(
        password: String,
        email: String,
    ): AppResult<AuthResponse, LoginError> {
        signInCallCount++
        return signInResult
    }

    override suspend fun refreshToken(oldRefreshToken: String): AppResult<AuthResponse, RefreshError> {
        refreshTokenCalls += oldRefreshToken
        return refreshTokenResult
    }

    override suspend fun verifyEmail(token: String): AppResult<Unit, VerifyEmailError> {
        lastVerifyEmailToken = token
        return verifyEmailResult
    }

    override suspend fun resendVerificationEmail(userId: Long): AppResult<Unit, VerifyEmailError> {
        resendVerificationEmailCalls += userId
        return resendVerificationEmailResult
    }

    override suspend fun requestPasswordReset(email: String) {
        requestPasswordResetCalls += email
    }

    override suspend fun validatePasswordResetToken(token: String): AppResult<String, PasswordResetError> {
        validatePasswordResetTokenCalls += token
        return validatePasswordResetTokenResult
    }

    override suspend fun confirmPasswordReset(
        token: String,
        newPassword: String,
    ): AppResult<Unit, PasswordResetError> =
        preparePasswordReset(token, newPassword).foldSuspend(
            onSuccess = ::completePasswordReset,
            onError = { AppResult.Error(it) },
        )

    override suspend fun preparePasswordReset(
        token: String,
        newPassword: String,
    ): AppResult<PreparedPasswordReset, PasswordResetError> {
        confirmPasswordResetCallCount++
        lastConfirmPasswordResetCall = ConfirmPasswordResetCall(token, newPassword)
        return confirmPasswordResetResult.fold(
            onSuccess = {
                AppResult.Success(
                    PreparedPasswordReset.NewPassword(
                        userId = 1,
                        hashedToken = token,
                        expectedPasswordHash = java.util.UUID.randomUUID().toString(),
                        newPasswordHash = java.util.UUID.randomUUID().toString(),
                    ),
                )
            },
            onError = { AppResult.Error(it) },
        )
    }

    override suspend fun completePasswordReset(prepared: PreparedPasswordReset): AppResult<Unit, PasswordResetError> =
        confirmPasswordResetResult
}
