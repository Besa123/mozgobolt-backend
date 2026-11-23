/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.validator

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.PasswordBreachChecker
import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.validation.PasswordValidationError
import com.mozgobolt.core.domain.validation.PasswordValidator

class StandardPasswordValidator(
    private val passwordBreachChecker: PasswordBreachChecker,
) : PasswordValidator {
    override suspend fun validate(password: String): AppResult<Unit, PasswordValidationError> {
        val normalized = PasswordPolicy.normalize(password)
        if (!PasswordPolicy.isValid(normalized)) return AppResult.Error(PasswordValidationError.INVALID)

        return passwordBreachChecker
            .isCompromised(normalized)
            .mapError { PasswordValidationError.BREACH_CHECK_UNAVAILABLE }
            .flatMap { compromised ->
                if (compromised) {
                    AppResult.Error(PasswordValidationError.INVALID)
                } else {
                    AppResult.Success(Unit)
                }
            }
    }
}
