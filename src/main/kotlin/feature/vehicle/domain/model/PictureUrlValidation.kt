/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue

private const val PICTURE_URL_FIELD_POINTER = "/pictureUrl"
private val SELF_PICTURE_ROUTE_PATTERN = Regex("""^/api/v1/vehicles/[1-9]\d*/picture$""")
private const val PHOTO_UPLOAD_REQUIRED_DETAIL =
    "Vehicle photos must be uploaded via POST /api/v1/companies/{companyId}/vehicles/{id}/picture"

/**
 * Validates that a request `pictureUrl` does not supply an external URL.
 * When [allowSelfRoute] is `true`, only the vehicle self-route syntax is permitted.
 */
fun validateVehiclePictureUploadOnlyIssues(
    pictureUrl: String?,
    allowSelfRoute: Boolean,
): List<ValidationIssue> {
    val issue =
        when {
            pictureUrl == null -> {
                null
            }

            allowSelfRoute && SELF_PICTURE_ROUTE_PATTERN.matches(pictureUrl) -> {
                null
            }

            else -> {
                ValidationIssue(
                    pointer = PICTURE_URL_FIELD_POINTER,
                    code = ValidationCodes.INVALID_VALUE,
                    detail = PHOTO_UPLOAD_REQUIRED_DETAIL,
                )
            }
        }
    return listOfNotNull(issue)
}

/**
 * Validates that a non-null PATCH `pictureUrl` matches [PictureUrl.selfRoute] for [vehicleId],
 * rejecting foreign routes and external URLs.
 */
fun validateVehiclePictureSelfRouteIssue(
    pictureUrl: String?,
    vehicleId: Long,
): ValidationIssue? {
    if (pictureUrl == null) return null
    return if (PictureUrl.parseSelfRoute(pictureUrl, vehicleId) != null) {
        null
    } else {
        ValidationIssue(
            pointer = PICTURE_URL_FIELD_POINTER,
            code = ValidationCodes.INVALID_VALUE,
            detail = PHOTO_UPLOAD_REQUIRED_DETAIL,
        )
    }
}
