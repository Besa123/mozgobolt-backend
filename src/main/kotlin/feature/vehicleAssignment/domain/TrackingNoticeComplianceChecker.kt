/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

/** Domain port verifying whether a driver has acknowledged the active workplace tracking notice. */
fun interface TrackingNoticeComplianceChecker {
    /** Returns `true` if no notice is active yet or [userId] acknowledged the current version for [companyId]. */
    suspend fun hasAcknowledgedCurrentTrackingNotice(
        userId: Long,
        companyId: Long,
    ): Boolean
}
