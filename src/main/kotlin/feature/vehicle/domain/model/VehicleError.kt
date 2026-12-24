/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

enum class VehicleError {
    NOT_A_MEMBER,
    NOT_ADMIN,
    VEHICLE_NOT_FOUND,
    INVALID_LICENSE_PLATE,
    LICENSE_PLATE_TAKEN,
    INVALID_IMAGE,
    VIRUS_SCANNER_UNAVAILABLE,
    MEDIA_STORAGE_UNAVAILABLE,
    PRECONDITION_FAILED,
}
