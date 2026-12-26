/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateDisplayNameIssues
import com.mozgobolt.core.routing.patch.PatchFieldSerializer
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.UpdateCompanyCommand
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")

@Serializable
data class UpdateCompanyRequestDto(
    @Serializable(with = PatchFieldSerializer::class)
    val name: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val legalName: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val registeredSeat: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val taxNumber: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val registrationNumber: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val commercialRegisterNumber: PatchField<String> = PatchField.Omitted,
    @SerialName("isMozgoboltNoticeAttested")
    @Serializable(with = PatchFieldSerializer::class)
    val mozgoboltNoticeAttested: PatchField<Boolean> = PatchField.Omitted,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> =
        buildList {
            addNamePatchIssues(name)
            addMozgoboltMetadataIssues(this@UpdateCompanyRequestDto)
        }
}

private fun MutableList<ValidationIssue>.addNamePatchIssues(name: PatchField<String>) {
    when (name) {
        PatchField.Omitted -> {
            // Omitted field leaves the existing name untouched.
        }

        PatchField.Null -> {
            add(
                ValidationIssue(
                    pointer = "/name",
                    code = ValidationCodes.INVALID_VALUE,
                    detail = "name cannot be null",
                ),
            )
        }

        is PatchField.Value -> {
            addAll(
                validateDisplayNameIssues(
                    name = name.value,
                    maxLength = DISPLAY_NAME_MAX_LENGTH,
                    pointer = "/name",
                    fieldLabel = "Company name",
                ),
            )
        }
    }
}

private fun MutableList<ValidationIssue>.addMozgoboltMetadataIssues(request: UpdateCompanyRequestDto) {
    addOptionalMetadataIssues(
        field = request.legalName,
        pointer = "/legalName",
        fieldName = "legalName",
        maxLength = CompanyConstraints.LEGAL_NAME_MAX_LENGTH,
    )
    addOptionalMetadataIssues(
        field = request.registeredSeat,
        pointer = "/registeredSeat",
        fieldName = "registeredSeat",
        maxLength = CompanyConstraints.REGISTERED_SEAT_MAX_LENGTH,
    )
    addOptionalMetadataIssues(
        field = request.taxNumber,
        pointer = "/taxNumber",
        fieldName = "taxNumber",
        maxLength = CompanyConstraints.TAX_NUMBER_MAX_LENGTH,
    )
    addOptionalMetadataIssues(
        field = request.registrationNumber,
        pointer = "/registrationNumber",
        fieldName = "registrationNumber",
        maxLength = CompanyConstraints.REGISTRATION_NUMBER_MAX_LENGTH,
    )
    addOptionalMetadataIssues(
        field = request.commercialRegisterNumber,
        pointer = "/commercialRegisterNumber",
        fieldName = "commercialRegisterNumber",
        maxLength = CompanyConstraints.COMMERCIAL_REGISTER_NUMBER_MAX_LENGTH,
    )
    if (request.mozgoboltNoticeAttested is PatchField.Null) {
        add(
            ValidationIssue(
                pointer = "/isMozgoboltNoticeAttested",
                code = ValidationCodes.INVALID_VALUE,
                detail = "isMozgoboltNoticeAttested cannot be null",
            ),
        )
    }
}

private fun MutableList<ValidationIssue>.addOptionalMetadataIssues(
    field: PatchField<String>,
    pointer: String,
    fieldName: String,
    maxLength: Int,
) {
    if (field !is PatchField.Value) return
    val trimmed = field.value.trim()
    if (trimmed.isEmpty()) {
        add(
            ValidationIssue(
                pointer = pointer,
                code = ValidationCodes.INVALID_VALUE,
                detail = "$fieldName must not be blank when provided",
            ),
        )
    }
    if (trimmed.length > maxLength) {
        add(
            ValidationIssue(
                pointer = pointer,
                code = ValidationCodes.TOO_LONG,
                detail = "$fieldName must be $maxLength characters or less",
            ),
        )
    }
    if (field.value.contains(CONTROL_OR_FORMAT_CHARS)) {
        add(
            ValidationIssue(
                pointer = pointer,
                code = ValidationCodes.INVALID_FORMAT,
                detail = "$fieldName contains invalid control characters",
            ),
        )
    }
}

fun UpdateCompanyRequestDto.toCommand(
    adminUserId: Long,
    companyId: Long,
    expectedVersion: Long,
): UpdateCompanyCommand =
    UpdateCompanyCommand(
        adminUserId = adminUserId,
        companyId = companyId,
        name = name,
        legalName = legalName,
        registeredSeat = registeredSeat,
        taxNumber = taxNumber,
        registrationNumber = registrationNumber,
        commercialRegisterNumber = commercialRegisterNumber,
        mozgoboltNoticeAttested = mozgoboltNoticeAttested,
        expectedVersion = expectedVersion,
    )
