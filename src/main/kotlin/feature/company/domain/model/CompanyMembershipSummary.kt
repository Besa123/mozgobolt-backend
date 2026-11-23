/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

import java.time.Instant

data class CompanyMembershipSummary(
    val companyId: Long,
    val companyName: String,
    val membershipRole: CompanyRole,
    val membershipId: Long = 0L,
    val joinedAt: Instant = Instant.EPOCH,
)
