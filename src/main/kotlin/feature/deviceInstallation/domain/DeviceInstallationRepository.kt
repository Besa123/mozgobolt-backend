/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.domain

import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import java.time.Instant

/** Persistence operations for user-owned device installations. */
interface DeviceInstallationRepository {
    /**
     * Registers an installation or refreshes its platform and [DeviceInstallation.updatedAt].
     * The installation ID has one current owner; registering it for another user transfers
     * ownership rather than allowing pushes to reach multiple accounts on the same app install.
     */
    suspend fun register(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
        now: Instant,
    ): DeviceInstallation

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

    /** Deletes every device installation currently owned by [userId] and returns the number of rows removed. */
    suspend fun deleteAllForUser(userId: Long): Int

    /**
     * Removes [installation] only if it is still the exact registration snapshot delivered to.
     * A stale push failure must not delete an installation that was transferred or re-registered
     * while the send was in flight.
     */
    suspend fun deleteIfCurrent(installation: DeviceInstallation): Boolean
}
