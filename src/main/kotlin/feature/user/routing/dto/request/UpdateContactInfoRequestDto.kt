/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateInternationalPhoneNumberIssues
import com.mozgobolt.core.domain.validation.validateMessengerUsernameIssues
import com.mozgobolt.core.domain.validation.validatePhoneNumberIssues
import com.mozgobolt.core.routing.patch.PatchFieldSerializer
import com.mozgobolt.feature.user.domain.model.UserContactInfoPatch
import kotlinx.serialization.Serializable

/**
 * Partial (`PATCH`) update for the authenticated user's contact information.
 *
 * Uses three-state [PatchField] semantics: omitted fields preserve existing values, explicit `null`
 * clears nullable contact fields (and fails validation for non-nullable visibility flags), and
 * concrete values update the corresponding fields.
 */
@Serializable
data class UpdateContactInfoRequestDto(
    @Serializable(with = PatchFieldSerializer::class)
    val phoneNumber: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val phoneNumberVisible: PatchField<Boolean> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val whatsappNumber: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val whatsappVisible: PatchField<Boolean> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val viberNumber: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val viberVisible: PatchField<Boolean> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val messengerUsername: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val messengerVisible: PatchField<Boolean> = PatchField.Omitted,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (phoneNumber is PatchField.Value) {
                addAll(validatePhoneNumberIssues(phoneNumber = phoneNumber.value, pointer = "/phoneNumber"))
            }
            if (whatsappNumber is PatchField.Value) {
                addAll(
                    validateInternationalPhoneNumberIssues(
                        phoneNumber = whatsappNumber.value,
                        pointer = "/whatsappNumber",
                        fieldName = "WhatsApp number",
                    ),
                )
            }
            if (viberNumber is PatchField.Value) {
                addAll(
                    validateInternationalPhoneNumberIssues(
                        phoneNumber = viberNumber.value,
                        pointer = "/viberNumber",
                        fieldName = "Viber number",
                    ),
                )
            }
            if (messengerUsername is PatchField.Value) {
                addAll(
                    validateMessengerUsernameIssues(
                        username = messengerUsername.value,
                        pointer = "/messengerUsername",
                    ),
                )
            }
            addNullBooleanIssueIfPresent(phoneNumberVisible, "phoneNumberVisible")
            addNullBooleanIssueIfPresent(whatsappVisible, "whatsappVisible")
            addNullBooleanIssueIfPresent(viberVisible, "viberVisible")
            addNullBooleanIssueIfPresent(messengerVisible, "messengerVisible")
        }
}

private fun MutableList<ValidationIssue>.addNullBooleanIssueIfPresent(
    field: PatchField<Boolean>,
    fieldName: String,
) {
    if (field is PatchField.Null) {
        add(
            ValidationIssue(
                pointer = "/$fieldName",
                code = ValidationCodes.INVALID_VALUE,
                detail = "$fieldName cannot be null",
            ),
        )
    }
}

fun UpdateContactInfoRequestDto.toDomainPatch() =
    UserContactInfoPatch(
        phoneNumber = phoneNumber,
        phoneNumberVisible = phoneNumberVisible,
        whatsappNumber = whatsappNumber,
        whatsappVisible = whatsappVisible,
        viberNumber = viberNumber,
        viberVisible = viberVisible,
        messengerUsername = messengerUsername,
        messengerVisible = messengerVisible,
    )
