/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

data class CurrentUserProfile(
    val id: Long,
    val email: String,
    val name: String,
    val role: UserRole,
    val emailVerified: Boolean,
    val contactInfo: UserContactInfo,
    val processingRestrictionState: ProcessingRestrictionState = ProcessingRestrictionState.NONE,
    val version: Long = 1L,
)
