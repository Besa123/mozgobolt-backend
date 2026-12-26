/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

/**
 * Snapshot of active (unreleased, unexpired) scoped legal-hold target IDs.
 */
data class ScopedLegalHolds(
    /** User IDs protected by an active legal hold. */
    val userIds: Set<Long> = emptySet(),
    /** Company IDs protected by an active legal hold. */
    val companyIds: Set<Long> = emptySet(),
    /** Vehicle IDs protected by an active legal hold. */
    val vehicleIds: Set<Long> = emptySet(),
) {
    /** Returns `true` when no user, company, or vehicle IDs are currently held. */
    val isEmpty: Boolean
        get() = userIds.isEmpty() && companyIds.isEmpty() && vehicleIds.isEmpty()
}

/**
 * Consistent snapshot of active legal holds, distinguishing a global hold from scoped holds.
 */
sealed interface ActiveLegalHoldState {
    /** An unreleased, unexpired global (unscoped) legal hold blocks all retention drops. */
    data object Global : ActiveLegalHoldState

    /** No global hold is active; [holds] contains any active scoped hold IDs. */
    data class Scoped(
        /** Active scoped user, company, and vehicle hold IDs. */
        val holds: ScopedLegalHolds,
    ) : ActiveLegalHoldState
}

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

    /** Returns all active scoped legal-hold IDs across users, companies, and vehicles. */
    suspend fun findActiveHoldScope(): ScopedLegalHolds =
        ScopedLegalHolds(
            userIds = findActiveHeldUserIds(),
            companyIds = findActiveHeldCompanyIds(),
            vehicleIds = findActiveHeldVehicleIds(),
        )

    /** Returns `true` when any unreleased, unexpired legal hold exists in the system. */
    suspend fun hasAnyActiveHold(): Boolean

    /**
     * Returns `true` when an unreleased, unexpired global (unscoped) legal hold exists.
     * Defaults to [hasAnyActiveHold] so implementations without scoped-global support fail closed.
     */
    suspend fun hasGlobalActiveHold(): Boolean = hasAnyActiveHold()

    /**
     * Returns a consistent snapshot of active holds, distinguishing a global hold from scoped holds.
     */
    suspend fun findActiveHoldState(): ActiveLegalHoldState =
        if (hasGlobalActiveHold()) {
            ActiveLegalHoldState.Global
        } else {
            ActiveLegalHoldState.Scoped(findActiveHoldScope())
        }
}

/** No-op [LegalHoldChecker] default for unit tests that do not exercise legal-hold blocks. */
object NoOpLegalHoldChecker : LegalHoldChecker {
    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

    override suspend fun hasActiveHoldForCompany(companyId: Long): Boolean = false

    override suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean = false

    override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

    override suspend fun findActiveHeldCompanyIds(): Set<Long> = emptySet()

    override suspend fun findActiveHeldVehicleIds(): Set<Long> = emptySet()

    override suspend fun findActiveHoldScope(): ScopedLegalHolds = ScopedLegalHolds()

    override suspend fun hasAnyActiveHold(): Boolean = false

    override suspend fun hasGlobalActiveHold(): Boolean = false

    override suspend fun findActiveHoldState(): ActiveLegalHoldState = ActiveLegalHoldState.Scoped(ScopedLegalHolds())
}
