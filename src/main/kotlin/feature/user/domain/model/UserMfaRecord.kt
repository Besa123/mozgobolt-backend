/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.time.Instant

private const val REDACTED_LABEL = "<redacted>"
private const val NONE_LABEL = "<none>"

data class UserMfaRecord(
    val userId: Long,
    val totpSecretEncrypted: String?,
    val totpPendingSecretEncrypted: String?,
    val totpEnabledAt: Instant?,
    val lastUsedTotpStep: Long?,
) {
    init {
        val hasSecret = totpSecretEncrypted != null
        val hasEnabledAt = totpEnabledAt != null
        require(hasSecret == hasEnabledAt) {
            "totpSecretEncrypted and totpEnabledAt must either both be set or both be null"
        }
        require(lastUsedTotpStep == null || lastUsedTotpStep >= 0L) {
            "lastUsedTotpStep must be non-negative when present"
        }
        require(hasEnabledAt || lastUsedTotpStep == null) {
            "lastUsedTotpStep cannot be set when TOTP is disabled"
        }
    }

    val isTotpEnabled: Boolean
        get() = totpEnabledAt != null && totpSecretEncrypted != null

    override fun toString(): String {
        val secretLabel = if (totpSecretEncrypted != null) REDACTED_LABEL else NONE_LABEL
        val pendingLabel = if (totpPendingSecretEncrypted != null) REDACTED_LABEL else NONE_LABEL
        val enabledAtLabel = totpEnabledAt?.toString() ?: NONE_LABEL
        val lastStepLabel = lastUsedTotpStep?.toString() ?: NONE_LABEL
        return "UserMfaRecord(userId=$userId, totpSecretEncrypted=$secretLabel, " +
            "totpPendingSecretEncrypted=$pendingLabel, " +
            "totpEnabledAt=$enabledAtLabel, lastUsedTotpStep=$lastStepLabel)"
    }
}
