/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationConstraints
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import kotlinx.serialization.Serializable

@Serializable
data class RegisterDeviceInstallationRequestDto(
    val installationId: String,
    val platform: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            val supportedPlatforms = DevicePlatform.entries.joinToString { it.name }
            validateInstallationIdIssue(installationId)?.let(::add)
            if (DevicePlatform.entries.none { it.name == platform }) {
                add(
                    ValidationIssue(
                        pointer = "/platform",
                        code = ValidationCodes.INVALID_VALUE,
                        detail = "Platform must be one of $supportedPlatforms",
                    ),
                )
            }
        }
}

private const val INSTALLATION_ID_POINTER = "/installationId"

internal fun validateInstallationIdIssue(installationId: String): ValidationIssue? {
    val maxLength = DeviceInstallationConstraints.INSTALLATION_ID_MAX_LENGTH
    return when {
        installationId.isBlank() -> {
            ValidationIssue(
                pointer = INSTALLATION_ID_POINTER,
                code = ValidationCodes.REQUIRED,
                detail = "Installation id is required",
            )
        }

        installationId.any { Character.isISOControl(it) } -> {
            ValidationIssue(
                pointer = INSTALLATION_ID_POINTER,
                code = ValidationCodes.INVALID_FORMAT,
                detail = "Installation id must not contain control characters",
            )
        }

        installationId.length > maxLength -> {
            ValidationIssue(
                pointer = INSTALLATION_ID_POINTER,
                code = ValidationCodes.TOO_LONG,
                detail = "Installation id must be $maxLength characters or less",
            )
        }

        else -> {
            null
        }
    }
}
