/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.request

import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import kotlin.test.Test
import kotlin.test.assertTrue

class JoinCompanyRequestDtoTest {
    @Test
    fun `a non-blank invite code has no validation errors`() {
        assertTrue(JoinCompanyRequestDto(inviteCode = "abc_12-3").validate().isEmpty())
    }

    @Test
    fun `a blank invite code is rejected`() {
        assertTrue(JoinCompanyRequestDto(inviteCode = "").validate().isNotEmpty())
    }

    @Test
    fun `a whitespace-only invite code is rejected`() {
        assertTrue(JoinCompanyRequestDto(inviteCode = "   ").validate().isNotEmpty())
    }

    @Test
    fun `an invite code with NUL control format chars spaces or invalid punctuation is rejected`() {
        assertTrue(JoinCompanyRequestDto(inviteCode = "abc\u0000def").validate().isNotEmpty())
        assertTrue(JoinCompanyRequestDto(inviteCode = "abc\u202Edef").validate().isNotEmpty())
        assertTrue(JoinCompanyRequestDto(inviteCode = "abc def").validate().isNotEmpty())
        assertTrue(JoinCompanyRequestDto(inviteCode = "abc!123").validate().isNotEmpty())
    }

    @Test
    fun `an invite code exceeding maximum length is rejected`() {
        val overMax = "a".repeat(CompanyConstraints.INVITE_CODE_LENGTH + 1)
        assertTrue(JoinCompanyRequestDto(inviteCode = overMax).validate().isNotEmpty())
    }
}
