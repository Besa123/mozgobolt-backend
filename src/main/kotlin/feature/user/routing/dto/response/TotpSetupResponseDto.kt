/*
 * SPDX-License-Identifier: Apache-2.0
 */

// The newly enrolled TOTP shared secret is intentionally returned once in the setup response.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.feature.user.routing.dto.response

import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import kotlinx.serialization.Serializable

@Serializable
data class TotpSetupResponseDto(
    val secret: String,
    val otpauthUri: String,
)

internal fun TotpSetupResult.toResponseDto(): TotpSetupResponseDto =
    TotpSetupResponseDto(
        secret = secret,
        otpauthUri = otpauthUri,
    )
