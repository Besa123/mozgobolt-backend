/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.request

import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.validateDisplayNameIssues
import kotlinx.serialization.Serializable

@Serializable
data class RenameCompanyRequestDto(
    val name: String,
) : ValidatedRequest {
    override fun validateIssues() =
        validateDisplayNameIssues(
            name = name,
            maxLength = DISPLAY_NAME_MAX_LENGTH,
            pointer = "/name",
            fieldLabel = "Company name",
        )
}
