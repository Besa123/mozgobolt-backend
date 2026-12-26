/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.response

import com.mozgobolt.feature.user.domain.model.CurrentUserProfile
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
data class CurrentUserResponseDto(
    val id: Long,
    val email: String,
    val name: String,
    val role: String,
    val emailVerified: Boolean,
    val contactInfo: ContactInfoResponseDto,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val processingRestrictionState: String = ProcessingRestrictionState.NONE.name,
)

fun CurrentUserProfile.toCurrentUserResponseDto() =
    CurrentUserResponseDto(
        id = id,
        email = email,
        name = name,
        role = role.name,
        emailVerified = emailVerified,
        contactInfo = contactInfo.toResponseDto(),
        processingRestrictionState = processingRestrictionState.name,
    )
