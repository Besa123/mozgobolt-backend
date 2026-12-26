/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.company.data.database.CompaniesTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or

data object VehicleAssignmentPauseIntervalsTable : LongIdTable("vehicle_assignment_pause_intervals") {
    val assignmentId =
        long("assignment_id")
            .references(
                VehicleAssignmentsTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val companyId =
        long("company_id")
            .references(
                CompaniesTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val pausedAt = timestamptz("paused_at")
    val resumedAt = timestamptz("resumed_at").nullable()

    init {
        index("vehicle_assignment_pause_intervals_assignment_paused_idx", false, assignmentId, pausedAt)
        uniqueIndex(
            "vehicle_assignment_pause_intervals_one_open_uq",
            assignmentId,
            filterCondition = { resumedAt.isNull() },
        )
        check("vehicle_assignment_pause_intervals_resumed_after_paused_check") {
            resumedAt.isNull() or (resumedAt greaterEq pausedAt)
        }
    }
}
