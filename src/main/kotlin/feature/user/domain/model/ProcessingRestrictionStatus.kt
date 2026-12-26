/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.time.Instant

data class ProcessingRestrictionStatus(
    val state: ProcessingRestrictionState,
    val reason: String?,
    val restrictedAt: Instant?,
)
