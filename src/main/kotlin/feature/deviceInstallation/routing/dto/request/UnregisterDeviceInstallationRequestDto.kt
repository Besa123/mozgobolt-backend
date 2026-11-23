/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import kotlinx.serialization.Serializable

@Serializable
data class UnregisterDeviceInstallationRequestDto(
    val installationId: String,
) : ValidatedRequest {
    override fun validateIssues() = listOfNotNull(validateInstallationIdIssue(installationId))
}
