/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import kotlinx.serialization.Serializable

@Serializable
data class AcknowledgeTrackingNoticeRequestDto(
    val legalDocumentVersionId: Long,
    val actorCapacity: String,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> =
        buildList {
            if (legalDocumentVersionId <= 0L) {
                add(
                    ValidationIssue(
                        pointer = "/legalDocumentVersionId",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "legalDocumentVersionId must be greater than zero",
                    ),
                )
            }
            validateActorCapacityIssue(actorCapacity)?.let(::add)
        }
}

private fun validateActorCapacityIssue(actorCapacity: String): ValidationIssue? {
    val allowed = ComplianceConstraints.ALLOWED_ACTOR_CAPACITIES.sorted().joinToString()
    return when {
        actorCapacity.isBlank() -> {
            ValidationIssue(
                pointer = "/actorCapacity",
                code = ValidationCodes.REQUIRED,
                detail = "actorCapacity is required",
            )
        }

        actorCapacity !in ComplianceConstraints.ALLOWED_ACTOR_CAPACITIES -> {
            ValidationIssue(
                pointer = "/actorCapacity",
                code = ValidationCodes.INVALID_VALUE,
                detail = "actorCapacity must be one of $allowed",
            )
        }

        else -> {
            null
        }
    }
}
