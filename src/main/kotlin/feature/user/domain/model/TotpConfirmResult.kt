/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

data class TotpConfirmResult(
    val recoveryCodes: List<String>,
) {
    init {
        require(recoveryCodes.isNotEmpty() && recoveryCodes.all(String::isNotBlank)) {
            "Recovery codes must be non-empty and non-blank"
        }
    }

    override fun toString(): String = "TotpConfirmResult(recoveryCodes=<redacted count=${recoveryCodes.size}>)"
}
