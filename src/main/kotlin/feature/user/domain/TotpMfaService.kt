/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import java.time.Instant

/** TOTP multi-factor enrollment, deactivation, and login-challenge verification use cases. */
interface TotpMfaService {
    /**
     * Verifies [currentPassword], stages a newly generated TOTP secret for [userId], and returns
     * the secret alongside an `otpauth://` provisioning URI.
     */
    suspend fun setupTotp(
        userId: Long,
        currentPassword: String,
    ): AppResult<TotpSetupResult, MfaError>

    /**
     * Verifies [totpCode] against the pending secret for [userId], activates TOTP, and returns
     * freshly generated single-use plaintext recovery codes once.
     */
    suspend fun confirmTotp(
        userId: Long,
        totpCode: String,
    ): AppResult<TotpConfirmResult, MfaError>

    /**
     * Verifies [currentPassword] and either [totpCode] or [recoveryCode] (exclusively), then
     * disables TOTP and deletes stored recovery codes for [userId].
     */
    suspend fun disableTotp(
        userId: Long,
        currentPassword: String,
        totpCode: String?,
        recoveryCode: String?,
    ): AppResult<Unit, MfaError>

    /**
     * Evaluates second-factor requirements for [userId] inside an already-active database
     * transaction where the user row is locked, enforcing monotonic TOTP steps and single-use
     * recovery codes against [databaseNow].
     */
    suspend fun verifySecondFactorInActiveTx(
        userId: Long,
        totpCode: String?,
        recoveryCode: String?,
        databaseNow: Instant,
    ): SecondFactorVerificationResult
}
