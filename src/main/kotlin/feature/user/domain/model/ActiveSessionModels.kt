/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.time.Instant

/** Aggregated active refresh-token family summary returned by persistence. */
data class ActiveSessionSummary(
    val familyId: String,
    val createdAt: Instant,
    val lastUsedAt: Instant,
    val expiresAt: Instant,
    val userAgentSummary: String?,
    val isDpopBound: Boolean,
) {
    init {
        require(familyId.isNotBlank()) { "Active session familyId must not be blank" }
        require(!expiresAt.isBefore(createdAt)) { "Active session expiresAt must not be before createdAt" }
    }
}

/** Active session view returned to the authenticated account owner. */
data class ActiveSessionInfo(
    val familyId: String,
    val createdAt: Instant,
    val lastUsedAt: Instant,
    val expiresAt: Instant,
    val userAgentSummary: String?,
    val isDpopBound: Boolean,
    val isCurrent: Boolean,
) {
    init {
        require(familyId.isNotBlank()) { "Active session familyId must not be blank" }
        require(!expiresAt.isBefore(createdAt)) { "Active session expiresAt must not be before createdAt" }
    }
}

/** Expected failures when revoking an individual session family. */
enum class SessionRevocationError {
    SESSION_NOT_FOUND,
}
