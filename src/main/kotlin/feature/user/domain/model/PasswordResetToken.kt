/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.time.Instant

data class PasswordResetToken(
    val id: Long,
    val userId: Long,
    val token: String,
    val expiresAt: Instant,
    val used: Boolean,
    val usedAt: Instant?,
    val createdAt: Instant,
)
