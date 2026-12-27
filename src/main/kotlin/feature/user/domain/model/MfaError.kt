/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

enum class MfaError {
    INVALID_CREDENTIALS,
    ACCOUNT_LOCKED,
    MFA_ALREADY_ENABLED,
    MFA_NOT_ENABLED,
    MFA_SETUP_NOT_STARTED,
    INVALID_MFA_CODE,
}
