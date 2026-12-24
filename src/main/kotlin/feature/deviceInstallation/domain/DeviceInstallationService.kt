/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationDeliveryException
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform

/** Use cases for registering devices and delivering push messages. */
interface DeviceInstallationService {
    /** Registers or refreshes a device installation for the user. */
    suspend fun registerInstallation(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
    ): AppResult<DeviceInstallation, DeviceInstallationError>

    /** Removes the specified installation when it belongs to the user. */
    suspend fun unregisterInstallation(
        userId: Long,
        installationId: String,
    ): AppResult<Unit, DeviceInstallationError>

    /** Removes the installation identified by [id] when it belongs to the user. */
    suspend fun unregisterInstallationById(
        userId: Long,
        id: Long,
    ): AppResult<Unit, DeviceInstallationError>

    /**
     * Attempts [data] delivery to the user-scoped rows found by ascending ID pages, bounded by the
     * initial maximum ID. New rows above that watermark are excluded, but this is not a database-wide
     * snapshot: updates or ownership transfers to existing rows may be observed on later pages.
     * Sends within a page are concurrent and independent. Invalid targets are conditionally removed
     * only if their registration has not changed.
     *
     * Non-stale per-device delivery or cleanup failures are aggregated after all pages are
     * attempted and reported with [DeviceInstallationDeliveryException]. Page-query failures and
     * caller cancellation propagate immediately. Retrying may redeliver to installations that
     * already succeeded.
     */
    suspend fun sendPush(
        userId: Long,
        data: Map<String, String>,
    )

    /**
     * Same as [sendPush] but each installation gets exactly one provider attempt. Used by the
     * durable sync-hint outbox, which owns retries itself. The default delegates to [sendPush] so
     * simple implementations and test doubles keep their existing behavior.
     */
    suspend fun sendPushOnce(
        userId: Long,
        data: Map<String, String>,
    ) {
        sendPush(userId, data)
    }
}
