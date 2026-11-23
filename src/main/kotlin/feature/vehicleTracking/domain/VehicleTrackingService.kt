/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryDispatchPlan
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint

/** Use cases for validating and ingesting vendor vehicle telemetry. */
interface VehicleTrackingService {
    /**
     * Validates telemetry, reserves its assignment sequence, and durably stages its history in the
     * same transaction. The returned plan is published to the live map after commit.
     */
    suspend fun prepareTelemetry(
        vendorUserId: Long,
        sessionFamilyId: String,
        points: List<TelemetryPoint>,
    ): AppResult<TelemetryDispatchPlan, TelemetryError>

    /**
     * Publishes the committed telemetry plan to the volatile live map. The hub may reject stale
     * updates or coalesce each vehicle to its final position; the durable history outbox is
     * independent of this local projection.
     */
    suspend fun publishTelemetry(plan: TelemetryDispatchPlan)

    /**
     * Resolves the vendor's currently active vehicle, then publishes and stages each plausible
     * point (see [GpsPlausibility]) against it — a point that fails the plausibility check is
     * dropped silently, not an error, the same way a tunnel's total signal loss is: the vehicle's
     * last good position just holds until a believable one arrives.
     */
    suspend fun ingestTelemetry(
        vendorUserId: Long,
        sessionFamilyId: String,
        points: List<TelemetryPoint>,
    ): AppResult<Unit, TelemetryError> =
        prepareTelemetry(vendorUserId, sessionFamilyId, points).foldSuspend(
            onSuccess = { plan ->
                publishTelemetry(plan)
                AppResult.Success(Unit)
            },
            onError = { error -> AppResult.Error(error) },
        )
}
