/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.domain

import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation

/** Loads saved locations belonging to buyers who favorited a company's vehicle. */
interface ProximityAlertCandidateRepository {
    /** Returns each saved location owned by a buyer who favorited [companyId]. */
    suspend fun findSavedLocationsForCompany(companyId: Long): List<UserSavedLocation>

    /**
     * Returns empty without locking when [candidateIds] is empty or [companyId] no longer exists.
     * Otherwise, acquires a shared company-row lock and returns candidate location IDs still owned
     * by current buyers who favorite it. Call inside the state transaction before sequence or
     * notification writes; favorite mutations take a conflicting lock on the same row.
     */
    suspend fun lockCurrentSavedLocationIdsForCompany(
        companyId: Long,
        candidateIds: Set<Long>,
    ): Set<Long>
}
