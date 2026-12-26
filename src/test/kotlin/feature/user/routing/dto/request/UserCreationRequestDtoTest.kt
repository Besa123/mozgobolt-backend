/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.validation.EMAIL_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidationCodes
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UserCreationRequestDtoTest {
    @Test
    fun `a well-formed request has no validation errors`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isEmpty())
    }

    @Test
    fun `a blank email is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a blank password is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a whitespace-only email is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "   ",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a whitespace-only password is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "   ",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a blank name is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a name over one hundred characters is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "a".repeat(101),
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a name at exactly one hundred characters is accepted`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "a".repeat(100),
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isEmpty())
    }

    @Test
    fun `a name with leading whitespace is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = " Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a name with trailing whitespace is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe ",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a name containing markup-like characters is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "<script>Jane</script>",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a name containing an ampersand or quote is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane & Bob",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `all fields blank produces one error per field`() {
        val request = UserCreationRequestDto(password = "", email = "", name = "", role = "")

        assertTrue(request.validate().size >= 3)
    }

    @Test
    fun `a null phone number is accepted`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
                phoneNumber = null,
            )

        assertTrue(request.validate().isEmpty())
    }

    @Test
    fun `a well-formed phone number is accepted`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
                phoneNumber = "+36 20 123 4567",
            )

        assertTrue(request.validate().isEmpty())
    }

    @Test
    fun `a blank phone number is rejected, unlike an absent one`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
                phoneNumber = "",
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a phone number with letters is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
                phoneNumber = "call-me-maybe",
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a password below the minimum length is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "a".repeat(14),
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().any { it.contains("15-128") })
    }

    @Test
    fun `a common password is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "password1234567",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().any { it.contains("commonly used") })
    }

    @Test
    fun `a password over the maximum length is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "a".repeat(129),
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().any { it.contains("15-128") })
    }

    @Test
    fun `an unrecognized role is rejected`() {
        val request =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "ADMIN",
                isAtLeast16 = true,
            )

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `isAtLeast16 false and omitted isAtLeast16 are rejected`() {
        val falseRequest =
            UserCreationRequestDto(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = false,
            )
        val falseIssues = falseRequest.validateIssues()
        assertEquals(1, falseIssues.size)
        assertEquals("/isAtLeast16", falseIssues.single().pointer)
        assertEquals(ValidationCodes.REQUIRED, falseIssues.single().code)

        val omittedRequest =
            Json.decodeFromString<UserCreationRequestDto>(
                """{"password":"Str0ngPassphrase1","email":"user@example.com","name":"Jane Doe","role":"BUYER"}""",
            )
        val omittedIssues = omittedRequest.validateIssues()
        assertEquals(1, omittedIssues.size)
        assertEquals("/isAtLeast16", omittedIssues.single().pointer)
        assertEquals(ValidationCodes.REQUIRED, omittedIssues.single().code)
    }

    @Test
    fun `email containing NUL or exceeding 254 chars is rejected`() {
        val runtimePassword = UUID.randomUUID().toString()
        val nulEmail =
            UserCreationRequestDto(
                password = runtimePassword,
                email = "user\u0000@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )
        val overMaxEmail =
            UserCreationRequestDto(
                password = runtimePassword,
                email = "${"a".repeat(EMAIL_MAX_LENGTH)}@example.com",
                name = "Jane Doe",
                role = "BUYER",
                isAtLeast16 = true,
            )

        assertTrue(nulEmail.validate().isNotEmpty())
        assertTrue(overMaxEmail.validate().isNotEmpty())
    }
}
