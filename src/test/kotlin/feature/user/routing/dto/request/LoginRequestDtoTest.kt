/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.validation.EMAIL_MAX_LENGTH
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertTrue

class LoginRequestDtoTest {
    @Test
    fun `a well-formed request has no validation errors`() {
        val request = LoginRequestDto(email = "user@example.com", password = "whatever-the-user-typed")

        assertTrue(request.validate().isEmpty())
    }

    @Test
    fun `a blank email is rejected`() {
        val request = LoginRequestDto(email = "", password = "whatever-the-user-typed")

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a blank password is rejected`() {
        val request = LoginRequestDto(email = "user@example.com", password = "")

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a whitespace-only email is rejected`() {
        val request = LoginRequestDto(email = "   ", password = "whatever-the-user-typed")

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `a whitespace-only password is rejected`() {
        val request = LoginRequestDto(email = "user@example.com", password = "   ")

        assertTrue(request.validate().isNotEmpty())
    }

    @Test
    fun `login intentionally does not enforce password strength rules`() {
        val request = LoginRequestDto(email = "user@example.com", password = "weak")

        assertTrue(request.validate().isEmpty())
    }

    @Test
    fun `passwords longer than MAX_LENGTH or expanding beyond MAX_LENGTH under NFKC are rejected`() {
        val tooLongRaw =
            LoginRequestDto(email = "user@example.com", password = "a".repeat(PasswordPolicy.MAX_LENGTH + 1))
        val tooLongNfkc = LoginRequestDto(email = "user@example.com", password = "\uFB03".repeat(43))

        assertTrue(tooLongRaw.validate().isNotEmpty())
        assertTrue(tooLongNfkc.validate().isNotEmpty())
    }

    @Test
    fun `email containing NUL control or format characters or exceeding 254 chars is rejected`() {
        val runtimePassword = UUID.randomUUID().toString()
        val nulEmail = LoginRequestDto(email = "user\u0000@example.com", password = runtimePassword)
        val bidiEmail = LoginRequestDto(email = "user\u202E@example.com", password = runtimePassword)
        val overMaxEmail =
            LoginRequestDto(
                email = "${"a".repeat(EMAIL_MAX_LENGTH)}@example.com",
                password = runtimePassword,
            )

        assertTrue(nulEmail.validate().isNotEmpty())
        assertTrue(bidiEmail.validate().isNotEmpty())
        assertTrue(overMaxEmail.validate().isNotEmpty())
    }
}
