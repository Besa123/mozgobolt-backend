/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.routing.dto.request

import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateDisplayNameIssues
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationConstraints
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import kotlinx.serialization.Serializable

@Serializable
data class CreateSavedLocationRequestDto(
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val radiusKm: Double,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            addAll(
                validateDisplayNameIssues(
                    name = label,
                    maxLength = DISPLAY_NAME_MAX_LENGTH,
                    pointer = "/label",
                    fieldLabel = "Label",
                ),
            )
            if (latitude !in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE) {
                add(
                    ValidationIssue(
                        pointer = "/latitude",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "Latitude must be between ${GeoBounds.MIN_LATITUDE} and ${GeoBounds.MAX_LATITUDE}",
                    ),
                )
            }
            if (longitude !in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE) {
                add(
                    ValidationIssue(
                        pointer = "/longitude",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "Longitude must be between ${GeoBounds.MIN_LONGITUDE} and ${GeoBounds.MAX_LONGITUDE}",
                    ),
                )
            }
            if (radiusKm !in SavedLocationConstraints.MIN_RADIUS_KM..SavedLocationConstraints.MAX_RADIUS_KM) {
                add(
                    ValidationIssue(
                        pointer = "/radiusKm",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail =
                            "Radius must be between ${SavedLocationConstraints.MIN_RADIUS_KM} and " +
                                "${SavedLocationConstraints.MAX_RADIUS_KM} km",
                    ),
                )
            }
        }
}
