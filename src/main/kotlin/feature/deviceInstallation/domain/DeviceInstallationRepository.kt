/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import java.time.Instant

/** Persistence operations for user-owned device installations. */
interface DeviceInstallationRepository {
    /**
     * Acquires a transaction-scoped `FOR NO KEY UPDATE` lock on [userId] before registration and
     * overflow eviction so concurrent registrations serialize in `users -> device_installations`
     * order matching `logoutAllSessions`.
     */
    suspend fun lockUserScopeForUpdate(userId: Long) {}

    /**
     * Registers an installation or refreshes its platform and [DeviceInstallation.updatedAt].
     * Rejects with [DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER] when the same
     * installation ID already belongs to a different user so cross-account hijacking is blocked.
     */
    suspend fun register(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
        now: Instant,
    ): AppResult<DeviceInstallation, DeviceInstallationError>

    /** Lists the device installations currently owned by [userId]. */
    suspend fun findAllForUser(userId: Long): List<DeviceInstallation>

    /** Returns the greatest persisted installation ID currently owned by [userId], or `null` when none exist. */
    suspend fun findLatestIdForUser(userId: Long): Long?

    /**
     * Reads at most [limit] installations for [userId], ordered by ID, after [afterId] and no later than
     * [throughId]. The upper bound lets a caller page a finite snapshot without holding a transaction open.
     */
    suspend fun findPageForUser(
        userId: Long,
        afterId: Long?,
        throughId: Long,
        limit: Int,
    ): List<DeviceInstallation>

    /** `true` if a matching row owned by [userId] existed and was deleted. */
    suspend fun deleteForUser(
        userId: Long,
        installationId: String,
    ): Boolean

    /** `true` if the row with [id] owned by [userId] existed and was deleted. */
    suspend fun deleteByIdForUser(
        userId: Long,
        id: Long,
    ): Boolean

    /** Deletes all installations in [ids] owned by [userId] in one batch and returns the number removed. */
    suspend fun deleteByIdsForUser(
        userId: Long,
        ids: Collection<Long>,
    ): Int = ids.count { id -> deleteByIdForUser(userId, id) }

    /** Deletes every device installation currently owned by [userId] and returns the number of rows removed. */
    suspend fun deleteAllForUser(userId: Long): Int

    /** Returns PostgreSQL's authoritative time within the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant = Instant.now()

    /**
     * Deletes up to [limit] idle device installations whose `updatedAt` is before [cutoff],
     * excluding any user IDs in [excludeUserIds] under active legal holds.
     */
    suspend fun deleteIdleBefore(
        cutoff: Instant,
        excludeUserIds: Set<Long> = emptySet(),
        limit: Int = 1_000,
    ): Int = 0

    /**
     * Removes [installation] only if it is still the exact registration snapshot delivered to.
     * A stale push failure must not delete an installation that was transferred or re-registered
     * while the send was in flight.
     */
    suspend fun deleteIfCurrent(installation: DeviceInstallation): Boolean
}
