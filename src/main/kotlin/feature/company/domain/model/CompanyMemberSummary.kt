/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

import java.time.Instant

data class CompanyMemberSummary(
    val userId: Long,
    val name: String,
    val role: CompanyRole,
    val hasActiveShiftInCompany: Boolean? = null,
    val membershipId: Long = 0L,
    val joinedAt: Instant = Instant.EPOCH,
)
