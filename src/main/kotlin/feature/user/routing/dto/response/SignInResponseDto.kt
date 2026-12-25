/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.response

import kotlinx.serialization.Serializable

@Serializable
data class SignInResponseDto(
    val accessToken: String,
    val refreshToken: String? = null,
)
