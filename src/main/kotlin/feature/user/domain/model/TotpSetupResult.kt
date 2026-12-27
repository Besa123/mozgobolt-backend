/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

data class TotpSetupResult(
    val secret: String,
    val otpauthUri: String,
) {
    init {
        require(secret.isNotBlank()) { "TOTP secret must not be blank" }
        require(otpauthUri.startsWith("otpauth://totp/")) { "otpauthUri must use otpauth://totp/ scheme" }
    }

    override fun toString(): String = "TotpSetupResult(secret=<redacted>, otpauthUri=<redacted>)"
}
