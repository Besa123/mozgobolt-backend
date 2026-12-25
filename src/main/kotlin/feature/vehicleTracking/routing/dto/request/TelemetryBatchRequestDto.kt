/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing.dto.request

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.utility.functions.runSyncCatching
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.UUID

internal const val MAX_TELEMETRY_POINTS_PER_REQUEST = 100

@Serializable
data class TelemetryPointDto(
    val latitude: Double,
    val longitude: Double,
    val recordedAt: String,
    val clientEventId: String? = null,
    val sequence: Long? = null,
) {
    fun toDomain(): TelemetryPoint =
        TelemetryPoint(
            latitude = latitude,
            longitude = longitude,
            recordedAt = Instant.parse(recordedAt),
            clientEventId = clientEventId?.let(UUID::fromString),
            clientSequence = sequence,
        )
}

@Serializable
data class TelemetryBatchRequestDto(
    val points: List<TelemetryPointDto>,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (points.isEmpty()) {
                add(
                    ValidationIssue(
                        pointer = "/points",
                        code = ValidationCodes.REQUIRED,
                        detail = "At least one telemetry point is required",
                    ),
                )
            }
            if (points.size > MAX_TELEMETRY_POINTS_PER_REQUEST) {
                add(
                    ValidationIssue(
                        pointer = "/points",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "A telemetry batch must not exceed $MAX_TELEMETRY_POINTS_PER_REQUEST points",
                    ),
                )
            }

            points.forEachIndexed { index, point ->
                validatePointIssues(index, point)
            }
        }
}

private fun MutableList<ValidationIssue>.validatePointIssues(
    index: Int,
    point: TelemetryPointDto,
) {
    if (point.latitude !in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE) {
        add(
            ValidationIssue(
                pointer = "/points/$index/latitude",
                code = ValidationCodes.OUT_OF_RANGE,
                detail =
                    "Point $index: latitude must be between " +
                        "${GeoBounds.MIN_LATITUDE} and ${GeoBounds.MAX_LATITUDE}",
            ),
        )
    }
    if (point.longitude !in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE) {
        add(
            ValidationIssue(
                pointer = "/points/$index/longitude",
                code = ValidationCodes.OUT_OF_RANGE,
                detail =
                    "Point $index: longitude must be between " +
                        "${GeoBounds.MIN_LONGITUDE} and ${GeoBounds.MAX_LONGITUDE}",
            ),
        )
    }
    if (runSyncCatching { Instant.parse(point.recordedAt) } is AppResult.Error) {
        add(
            ValidationIssue(
                pointer = "/points/$index/recordedAt",
                code = ValidationCodes.INVALID_FORMAT,
                detail = "Point $index: recordedAt must be a valid ISO-8601 instant",
            ),
        )
    }
    if (point.clientEventId != null && runSyncCatching { UUID.fromString(point.clientEventId) } is AppResult.Error) {
        add(
            ValidationIssue(
                pointer = "/points/$index/clientEventId",
                code = ValidationCodes.INVALID_FORMAT,
                detail = "Point $index: clientEventId must be a valid UUID",
            ),
        )
    }
    if (point.sequence != null && point.sequence < 0L) {
        add(
            ValidationIssue(
                pointer = "/points/$index/sequence",
                code = ValidationCodes.OUT_OF_RANGE,
                detail = "Point $index: sequence must be non-negative",
            ),
        )
    }
}
