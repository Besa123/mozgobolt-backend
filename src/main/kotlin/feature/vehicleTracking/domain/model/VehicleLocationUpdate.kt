/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain.model

import java.time.Instant
import java.util.UUID

/**
 * [cellId] is computed once, at ingestion, and carried alongside the coordinate from then on —
 * both the fast-path hub and the durable history persist it, rather than each recomputing it (or
 * one of them silently drifting from the other if the indexing scheme ever changes). Device
 * [recordedAt] is retained as event time; [locationSequence] and [receivedAt] define server order
 * and freshness.
 */
data class VehicleLocationUpdate(
    val vehicleId: Long,
    val vendorUserId: Long,
    val latitude: Double,
    val longitude: Double,
    val recordedAt: Instant,
    val cellId: CellId,
    /** False by default so an update is never buyer-visible without an explicit shift consent. */
    val sharesLocationWithCustomers: Boolean = false,
    // Which driving session this point was recorded during — always set by real ingestion
    // (VehicleTrackingServiceI), backs the retention purge's session-scoped cutoff. Defaulted to
    // null so existing tests unconcerned with retention/session-linkage don't need updating.
    val assignmentId: Long? = null,
    /** Retained across in-memory retries so an uncertain commit cannot duplicate this point. */
    val idempotencyKey: UUID = UUID.randomUUID(),
    /** Monotonic order reserved by PostgreSQL for this assignment; zero is legacy/test data. */
    val locationSequence: Long = 0,
    /** Server receipt time used for freshness; [recordedAt] remains device event time. */
    val receivedAt: Instant = recordedAt,
    /** Optional client-assigned sequence number for monotonic ordering within a shift. */
    val clientSequence: Long? = null,
)
