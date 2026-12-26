/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain.model

import java.time.Instant

enum class LegalHoldType {
    NAIH_CONTESTED,
    CRIMINAL_OR_COURT_HOLD,
    DSAR_SNAPSHOT_HOLD,
    ART_17_3_E_CLAIM,
}

data class LegalHoldRecord(
    val id: Long,
    val holdType: LegalHoldType,
    val subjectUserId: Long?,
    val companyId: Long?,
    val vehicleId: Long?,
    val referenceId: String,
    val holdExpiresAt: Instant?,
    val createdAt: Instant,
    val releasedAt: Instant?,
)
