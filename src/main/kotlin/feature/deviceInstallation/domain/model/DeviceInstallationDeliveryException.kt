/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.domain.model

/** Sanitized aggregate error reported after all enumerated installations have been attempted. */
class DeviceInstallationDeliveryException(
    val failedInstallationCount: Int,
) : RuntimeException("Push delivery failed for $failedInstallationCount installation(s)") {
    init {
        require(failedInstallationCount > 0) { "At least one push delivery must have failed" }
    }
}
