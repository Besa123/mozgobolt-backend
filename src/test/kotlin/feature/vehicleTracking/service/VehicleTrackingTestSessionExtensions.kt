/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.vehicleAssignment.testSessionFamilyId
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint

suspend fun VehicleTrackingService.ingestTelemetry(
    vendorUserId: Long,
    points: List<TelemetryPoint>,
): AppResult<Unit, TelemetryError> =
    ingestTelemetry(vendorUserId, testSessionFamilyId(vendorUserId), points)
