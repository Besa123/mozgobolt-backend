/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import java.time.Instant
import kotlin.math.round

private const val BUYER_COORDINATE_PRECISION_SCALE = 1_000.0
private const val BUYER_TIMESTAMP_BUCKET_SECONDS = 30L

internal fun buyerVisiblePoint(
    latitude: Double,
    longitude: Double,
): GeoPoint = GeoPoint(roundBuyerCoordinate(latitude), roundBuyerCoordinate(longitude))

internal fun roundBuyerCoordinate(value: Double): Double =
    round(value * BUYER_COORDINATE_PRECISION_SCALE) / BUYER_COORDINATE_PRECISION_SCALE

internal fun roundBuyerTimestamp(timestamp: Instant): Instant =
    Instant.ofEpochSecond(
        Math.floorDiv(timestamp.epochSecond, BUYER_TIMESTAMP_BUCKET_SECONDS) * BUYER_TIMESTAMP_BUCKET_SECONDS,
    )
