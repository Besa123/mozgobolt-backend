/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.time.Instant

data class User(
    val id: Long,
    val email: String,
    val name: String,
    val passwordHash: String,
    val role: UserRole,
    val phoneNumber: String? = null,
    val phoneNumberVisible: Boolean = true,
    val whatsappNumber: String? = null,
    val whatsappVisible: Boolean = true,
    val viberNumber: String? = null,
    val viberVisible: Boolean = true,
    val messengerUsername: String? = null,
    val messengerVisible: Boolean = true,
    val failedLoginAttempts: Int = 0,
    val lockedUntil: Instant? = null,
    val isEmailVerified: Boolean = false,
    val processingRestrictionState: ProcessingRestrictionState = ProcessingRestrictionState.NONE,
    val version: Long = 1L,
)

/** A persisted lock remains active only while [User.lockedUntil] is after [now]. */
fun User.isLockedAt(now: Instant): Boolean = lockedUntil?.isAfter(now) == true
