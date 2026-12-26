/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.routing.patch.PatchFieldSerializer
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicle.domain.model.validateVehiclePictureUploadOnlyIssues
import kotlinx.serialization.Serializable

@Serializable
data class UpdateVehicleRequestDto(
    @Serializable(with = PatchFieldSerializer::class)
    val licensePlate: PatchField<String> = PatchField.Omitted,
    @Serializable(with = PatchFieldSerializer::class)
    val pictureUrl: PatchField<String> = PatchField.Omitted,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            when (licensePlate) {
                PatchField.Omitted -> {
                }

                PatchField.Null -> {
                    add(
                        ValidationIssue(
                            pointer = "/licensePlate",
                            code = ValidationCodes.INVALID_VALUE,
                            detail = "licensePlate cannot be null",
                        ),
                    )
                }

                is PatchField.Value -> {
                    addAll(validateLicensePlateIssues(licensePlate.value))
                }
            }
            if (pictureUrl is PatchField.Value) {
                addAll(validateVehiclePictureUploadOnlyIssues(pictureUrl = pictureUrl.value, allowSelfRoute = true))
            }
        }
}

fun UpdateVehicleRequestDto.toDomain() =
    VehicleUpdate(
        licensePlate = licensePlate,
        pictureUrl = pictureUrl,
    )
