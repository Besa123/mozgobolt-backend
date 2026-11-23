/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

import java.time.Instant

data class CompanyMembership(
    val id: Long,
    val companyId: Long,
    val userId: Long,
    val role: CompanyRole,
    val joinedAt: Instant,
)
