/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain.model

import java.time.Instant

/** Database-assigned order and receipt time for one accepted telemetry batch. */
data class TelemetrySequenceReservation(
    val firstSequence: Long,
    val receivedAt: Instant,
)
