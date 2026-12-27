/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import com.mozgobolt.core.domain.security.DpopProofContext
import com.mozgobolt.core.modules.plugin.AuthorizationHeader
import com.mozgobolt.core.modules.plugin.DpopHeaderExtraction
import com.mozgobolt.feature.user.routing.dto.request.MfaConfirmRequestDto
import com.mozgobolt.feature.user.routing.dto.request.MfaDisableRequestDto
import com.mozgobolt.feature.user.routing.dto.request.MfaSetupRequestDto
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class DesignByContractBatch3Test {
    @Test
    fun `UserMfaRecord enforces coupled enabled state and non-negative monotonic step invariants`() {
        val now = Instant.parse("2026-08-01T12:00:00Z")

        assertFailsWith<IllegalArgumentException> {
            UserMfaRecord(
                userId = 1L,
                totpSecretEncrypted = "enc",
                totpPendingSecretEncrypted = null,
                totpEnabledAt = null,
                lastUsedTotpStep = null,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            UserMfaRecord(
                userId = 1L,
                totpSecretEncrypted = null,
                totpPendingSecretEncrypted = null,
                totpEnabledAt = now,
                lastUsedTotpStep = null,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            UserMfaRecord(
                userId = 1L,
                totpSecretEncrypted = "enc",
                totpPendingSecretEncrypted = null,
                totpEnabledAt = now,
                lastUsedTotpStep = -1L,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            UserMfaRecord(
                userId = 1L,
                totpSecretEncrypted = null,
                totpPendingSecretEncrypted = null,
                totpEnabledAt = null,
                lastUsedTotpStep = 10L,
            )
        }
    }

    @Test
    fun `DPoP, TOTP, and active session models reject invalid construction`() {
        val now = Instant.parse("2026-08-01T12:00:00Z")

        assertFailsWith<IllegalArgumentException> {
            DpopProofContext(httpMethod = " ", canonicalHttpUri = "https://api.example/x")
        }
        assertFailsWith<IllegalArgumentException> {
            DpopProofContext(httpMethod = "GET", canonicalHttpUri = " ")
        }
        assertFailsWith<IllegalArgumentException> {
            DpopProofContext(httpMethod = "GET", canonicalHttpUri = "https://api.example/x", expectedJkt = " ")
        }
        assertFailsWith<IllegalArgumentException> {
            TotpSetupResult(secret = " ", otpauthUri = "otpauth://totp/MozgoBolt:u")
        }
        assertFailsWith<IllegalArgumentException> {
            TotpSetupResult(secret = "JBSWY3DPEHPK3PXP", otpauthUri = "https://not-otpauth")
        }
        assertFailsWith<IllegalArgumentException> {
            TotpConfirmResult(recoveryCodes = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            ActiveSessionSummary(
                familyId = " ",
                createdAt = now,
                lastUsedAt = now,
                expiresAt = now.plusSeconds(60),
                userAgentSummary = null,
                isDpopBound = false,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ActiveSessionInfo(
                familyId = UUID.randomUUID().toString(),
                createdAt = now,
                lastUsedAt = now,
                expiresAt = now.minusSeconds(1),
                userAgentSummary = null,
                isDpopBound = false,
                isCurrent = true,
            )
        }
    }

    @Test
    fun `sensitive MFA and DPoP models redact secrets in toString`() {
        val opaqueSecret = "opaque-${UUID.randomUUID()}"
        val opaqueCode = "code-${UUID.randomUUID()}"
        val now = Instant.parse("2026-08-01T12:00:00Z")

        val candidates =
            listOf(
                MfaSetupRequestDto(currentPassword = opaqueSecret).toString(),
                MfaConfirmRequestDto(totpCode = opaqueCode).toString(),
                MfaDisableRequestDto(
                    currentPassword = opaqueSecret,
                    totpCode = opaqueCode,
                    recoveryCode = opaqueSecret,
                ).toString(),
                UserMfaRecord(
                    userId = 7L,
                    totpSecretEncrypted = opaqueSecret,
                    totpPendingSecretEncrypted = opaqueCode,
                    totpEnabledAt = now,
                    lastUsedTotpStep = 100L,
                ).toString(),
                AuthorizationHeader(scheme = "DPoP", rawToken = opaqueSecret).toString(),
                DpopHeaderExtraction.Present(raw = opaqueSecret).toString(),
            )

        candidates.forEach { rendered ->
            assertFalse(opaqueSecret in rendered, "Secret leaked in toString: $rendered")
            assertFalse(opaqueCode in rendered, "Code leaked in toString: $rendered")
        }
    }
}
