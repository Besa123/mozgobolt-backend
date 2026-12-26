/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.request

import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateDisplayNameIssues
import com.mozgobolt.feature.vehicle.domain.model.VehicleConstraints
import com.mozgobolt.feature.vehicle.domain.model.validateVehiclePictureUploadOnlyIssues
import kotlinx.serialization.Serializable

@Serializable
data class CreateVehicleRequestDto(
    val label: String,
    val licensePlate: String,
    val pictureUrl: String? = null,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            addAll(
                validateDisplayNameIssues(
                    name = label,
                    maxLength = DISPLAY_NAME_MAX_LENGTH,
                    pointer = "/label",
                    fieldLabel = "Vehicle label",
                ),
            )
            addAll(validateLicensePlateIssues(licensePlate))
            addAll(validateVehiclePictureUploadOnlyIssues(pictureUrl = pictureUrl, allowSelfRoute = false))
        }
}

internal fun validateLicensePlateIssues(licensePlate: String): List<ValidationIssue> =
    buildList {
        if (licensePlate.isBlank()) {
            add(
                ValidationIssue(
                    pointer = "/licensePlate",
                    code = ValidationCodes.REQUIRED,
                    detail = "License plate is required",
                ),
            )
        }
        if (licensePlate.length > VehicleConstraints.LICENSE_PLATE_MAX_LENGTH) {
            add(
                ValidationIssue(
                    pointer = "/licensePlate",
                    code = ValidationCodes.TOO_LONG,
                    detail = "License plate must be ${VehicleConstraints.LICENSE_PLATE_MAX_LENGTH} characters or less",
                ),
            )
        }
    }
