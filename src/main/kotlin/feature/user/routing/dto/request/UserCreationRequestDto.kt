/*
 * SPDX-License-Identifier: Apache-2.0
 */

// Credential fields are required for inbound request deserialization, not API response serialization.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateDisplayNameIssues
import com.mozgobolt.core.domain.validation.validateEmailInputIssues
import com.mozgobolt.core.domain.validation.validateInternationalPhoneNumberIssues
import com.mozgobolt.core.domain.validation.validateMessengerUsernameIssues
import com.mozgobolt.core.domain.validation.validatePhoneNumberIssues
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.serialization.Serializable

@Serializable
data class UserCreationRequestDto(
    val password: String,
    val email: String,
    val name: String,
    val role: String,
    val phoneNumber: String? = null,
    val whatsappNumber: String? = null,
    val viberNumber: String? = null,
    val messengerUsername: String? = null,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            val allowedRoles = UserRole.entries.joinToString { it.name }

            addAll(validateEmailInputIssues(email = email, pointer = "/email"))
            if (password.isBlank()) {
                add(
                    ValidationIssue(
                        pointer = "/password",
                        code = ValidationCodes.REQUIRED,
                        detail = "Password is required",
                    ),
                )
            } else if (password.length > PasswordPolicy.MAX_LENGTH || !PasswordPolicy.isValid(password)) {
                val code =
                    if (password.length > PasswordPolicy.MAX_LENGTH) {
                        ValidationCodes.TOO_LONG
                    } else {
                        ValidationCodes.INVALID_FORMAT
                    }
                add(
                    ValidationIssue(
                        pointer = "/password",
                        code = code,
                        detail = "Password must be 15-128 characters and not commonly used",
                    ),
                )
            }
            if (UserRole.entries.none { it.name == role }) {
                add(
                    ValidationIssue(
                        pointer = "/role",
                        code = ValidationCodes.INVALID_VALUE,
                        detail = "Role must be one of $allowedRoles",
                    ),
                )
            }
            addAll(validateDisplayNameIssues(name = name, maxLength = DISPLAY_NAME_MAX_LENGTH, pointer = "/name"))
            addAll(validatePhoneNumberIssues(phoneNumber = phoneNumber, pointer = "/phoneNumber"))
            addAll(
                validateInternationalPhoneNumberIssues(
                    phoneNumber = whatsappNumber,
                    pointer = "/whatsappNumber",
                    fieldName = "WhatsApp number",
                ),
            )
            addAll(
                validateInternationalPhoneNumberIssues(
                    phoneNumber = viberNumber,
                    pointer = "/viberNumber",
                    fieldName = "Viber number",
                ),
            )
            addAll(validateMessengerUsernameIssues(username = messengerUsername, pointer = "/messengerUsername"))
        }
}
