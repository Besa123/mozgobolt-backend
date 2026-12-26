/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain.model

import java.time.Instant

data class VehicleAssignmentPauseInterval(
    val id: Long,
    val assignmentId: Long,
    val companyId: Long,
    val pausedAt: Instant,
    val resumedAt: Instant?,
)
