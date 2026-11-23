/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.patch.applyNonNullTo
import com.mozgobolt.core.domain.patch.applyTo

/** Partial update patch for a user's contact details and channel visibility flags. */
data class UserContactInfoPatch(
    val phoneNumber: PatchField<String> = PatchField.Omitted,
    val phoneNumberVisible: PatchField<Boolean> = PatchField.Omitted,
    val whatsappNumber: PatchField<String> = PatchField.Omitted,
    val whatsappVisible: PatchField<Boolean> = PatchField.Omitted,
    val viberNumber: PatchField<String> = PatchField.Omitted,
    val viberVisible: PatchField<Boolean> = PatchField.Omitted,
    val messengerUsername: PatchField<String> = PatchField.Omitted,
    val messengerVisible: PatchField<Boolean> = PatchField.Omitted,
)

/** Merges this patch onto [current], preserving omitted fields and version. */
fun UserContactInfoPatch.applyTo(current: UserContactInfo): UserContactInfo =
    UserContactInfo(
        phoneNumber = phoneNumber.applyTo(current.phoneNumber),
        phoneNumberVisible = phoneNumberVisible.applyNonNullTo(current.phoneNumberVisible),
        whatsappNumber = whatsappNumber.applyTo(current.whatsappNumber),
        whatsappVisible = whatsappVisible.applyNonNullTo(current.whatsappVisible),
        viberNumber = viberNumber.applyTo(current.viberNumber),
        viberVisible = viberVisible.applyNonNullTo(current.viberVisible),
        messengerUsername = messengerUsername.applyTo(current.messengerUsername),
        messengerVisible = messengerVisible.applyNonNullTo(current.messengerVisible),
        version = current.version,
    )
