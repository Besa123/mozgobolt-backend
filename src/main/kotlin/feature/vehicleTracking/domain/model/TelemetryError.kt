/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain.model

enum class TelemetryError {
    NOT_LINKED_TO_VEHICLE,
    SHIFT_OWNED_BY_ANOTHER_SESSION,
    PROCESSING_RESTRICTED,
}
