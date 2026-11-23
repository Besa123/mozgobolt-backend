/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.PreparedPasswordReset
import com.mozgobolt.feature.user.domain.model.PreparedUserRegistration
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.UserRegistrationInput

/** Password-heavy preparation separated from short, idempotent database mutations. */
interface PreparedAccountOperations {
    /** Validates input and performs password hashing without holding a database transaction. */
    suspend fun prepareUserRegistration(
        input: UserRegistrationInput,
    ): AppResult<PreparedUserRegistration, RegisterError>

    /** Writes the prepared account and its verification-email intent atomically. */
    suspend fun completeUserRegistration(prepared: PreparedUserRegistration): AppResult<Unit, RegisterError>

    /** Validates a reset token and performs password work outside the mutation transaction. */
    suspend fun preparePasswordReset(
        token: String,
        newPassword: String,
    ): AppResult<PreparedPasswordReset, PasswordResetError>

    /** Revalidates and consumes the prepared reset token atomically. */
    suspend fun completePasswordReset(prepared: PreparedPasswordReset): AppResult<Unit, PasswordResetError>
}
