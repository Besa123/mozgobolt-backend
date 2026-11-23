/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.domain

import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch

/** Evaluates telemetry batches for buyer proximity alerts. */
interface ProximityAlertService {
    /**
     * Checks whether any point in [batch] should trigger an "a vehicle you follow is nearby" push.
     * The assignment and sequence range come from PostgreSQL; implementations must not apply a
     * transition after a newer reservation has superseded the batch. Resolve candidates once for
     * the batch and isolate point-transition failures so later points can still be checked. If a
     * savepoint cannot be established or recovered, stop evaluation and let the outer transaction
     * roll back. Deliver claimed pushes only after their database transaction commits.
     * Operational failures are best-effort and must not fail telemetry ingestion; cancellation is
     * still propagated.
     */
    suspend fun evaluateBatch(batch: ProximityAlertBatch)
}
