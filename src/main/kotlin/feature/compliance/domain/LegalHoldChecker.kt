/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

/**
 * Evaluates active statutory legal holds (`Infotv. § 61(6)-(7)`, `GDPR Art. 17(3)(e)`, `EDPB 1/2022`)
 * before account erasure, location wipes, or retention purges destroy evidence.
 */
interface LegalHoldChecker {
    /** Returns `true` when an unreleased, unexpired legal hold currently applies to [userId]. */
    suspend fun hasActiveHoldForUser(userId: Long): Boolean

    /** Returns `true` when an unreleased, unexpired legal hold currently applies to [companyId]. */
    suspend fun hasActiveHoldForCompany(companyId: Long): Boolean = false

    /** Returns `true` when an unreleased, unexpired legal hold currently applies to [vehicleId]. */
    suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean = false

    /** Returns all user IDs currently protected by an unreleased, unexpired legal hold. */
    suspend fun findActiveHeldUserIds(): Set<Long>

    /** Returns all company IDs currently protected by an unreleased, unexpired legal hold. */
    suspend fun findActiveHeldCompanyIds(): Set<Long> = emptySet()

    /** Returns all vehicle IDs currently protected by an unreleased, unexpired legal hold. */
    suspend fun findActiveHeldVehicleIds(): Set<Long> = emptySet()

    /** Returns `true` when any unreleased, unexpired legal hold exists in the system. */
    suspend fun hasAnyActiveHold(): Boolean
}

/** No-op [LegalHoldChecker] default for unit tests that do not exercise legal-hold blocks. */
object NoOpLegalHoldChecker : LegalHoldChecker {
    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

    override suspend fun hasActiveHoldForCompany(companyId: Long): Boolean = false

    override suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean = false

    override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

    override suspend fun findActiveHeldCompanyIds(): Set<Long> = emptySet()

    override suspend fun findActiveHeldVehicleIds(): Set<Long> = emptySet()

    override suspend fun hasAnyActiveHold(): Boolean = false
}
