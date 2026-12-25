/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidationCodes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateContactInfoRequestDtoTest {
    @Test
    fun `omitted and explicit null string fields produce no validation issues`() {
        val omitted = UpdateContactInfoRequestDto()
        assertTrue(omitted.validateIssues().isEmpty())

        val cleared =
            UpdateContactInfoRequestDto(
                phoneNumber = PatchField.Null,
                whatsappNumber = PatchField.Null,
                viberNumber = PatchField.Null,
                messengerUsername = PatchField.Null,
                phoneNumberVisible = PatchField.Value(false),
                whatsappVisible = PatchField.Value(true),
                viberVisible = PatchField.Value(false),
                messengerVisible = PatchField.Value(true),
            )
        assertTrue(cleared.validateIssues().isEmpty())
    }

    @Test
    fun `invalid contact values and null visibility booleans report pointer-scoped issues`() {
        val invalid =
            UpdateContactInfoRequestDto(
                phoneNumber = PatchField.Value("not-a-phone"),
                whatsappNumber = PatchField.Value("bad-wa"),
                viberNumber = PatchField.Value("bad-viber"),
                messengerUsername = PatchField.Value("bad user!@#"),
                phoneNumberVisible = PatchField.Null,
                whatsappVisible = PatchField.Null,
                viberVisible = PatchField.Null,
                messengerVisible = PatchField.Null,
            )

        val issues = invalid.validateIssues()
        val pointers = issues.map { it.pointer }.toSet()

        assertTrue("/phoneNumber" in pointers)
        assertTrue("/whatsappNumber" in pointers)
        assertTrue("/viberNumber" in pointers)
        assertTrue("/messengerUsername" in pointers)
        assertTrue("/phoneNumberVisible" in pointers)
        assertTrue("/whatsappVisible" in pointers)
        assertTrue("/viberVisible" in pointers)
        assertTrue("/messengerVisible" in pointers)
        assertTrue(
            issues
                .filter { it.pointer.endsWith("Visible") }
                .all { it.code == ValidationCodes.INVALID_VALUE },
        )
    }

    @Test
    fun `toDomainPatch preserves three-state patch fields`() {
        val dto =
            UpdateContactInfoRequestDto(
                phoneNumber = PatchField.Value("+36201234567"),
                whatsappNumber = PatchField.Null,
                viberVisible = PatchField.Value(true),
            )

        val patch = dto.toDomainPatch()
        assertEquals(PatchField.Value("+36201234567"), patch.phoneNumber)
        assertEquals(PatchField.Null, patch.whatsappNumber)
        assertEquals(PatchField.Omitted, patch.viberNumber)
        assertEquals(PatchField.Value(true), patch.viberVisible)
    }
}
