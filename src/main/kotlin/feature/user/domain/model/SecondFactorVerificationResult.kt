/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

sealed interface SecondFactorVerificationResult {
    data object NotRequired : SecondFactorVerificationResult

    data object VerifiedTotp : SecondFactorVerificationResult

    data object VerifiedRecoveryCode : SecondFactorVerificationResult

    data object MfaRequired : SecondFactorVerificationResult

    data object InvalidCode : SecondFactorVerificationResult
}
