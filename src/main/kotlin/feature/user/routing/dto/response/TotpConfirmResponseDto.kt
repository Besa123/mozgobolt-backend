/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.response

import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import kotlinx.serialization.Serializable

@Serializable
data class TotpConfirmResponseDto(
    val recoveryCodes: List<String>,
)

internal fun TotpConfirmResult.toResponseDto(): TotpConfirmResponseDto =
    TotpConfirmResponseDto(
        recoveryCodes = recoveryCodes,
    )
