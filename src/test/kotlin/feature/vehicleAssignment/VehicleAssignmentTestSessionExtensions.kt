/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import java.util.UUID

fun testSessionFamilyId(userId: Long): String =
    UUID.nameUUIDFromBytes("vehicle-assignment-test-session-$userId".encodeToByteArray()).toString()

suspend fun VehicleAssignmentService.link(
    vendorUserId: Long,
    vehicleId: Long,
    shareLocationWithCustomers: Boolean = false,
    expectedCurrentAssignmentId: Long? = null,
): AppResult<VehicleAssignment, VehicleAssignmentError> =
    link(
        vendorUserId = vendorUserId,
        vehicleId = vehicleId,
        sessionFamilyId = testSessionFamilyId(vendorUserId),
        shareLocationWithCustomers = shareLocationWithCustomers,
        expectedCurrentAssignmentId = expectedCurrentAssignmentId,
    )
