/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.domain.model

import java.time.Instant

data class CompanyFavorite(
    val userId: Long,
    val companyId: Long,
    val createdAt: Instant,
)
