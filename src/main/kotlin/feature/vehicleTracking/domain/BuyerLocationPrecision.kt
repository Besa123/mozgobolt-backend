/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import kotlin.math.round

private const val BUYER_COORDINATE_PRECISION_SCALE = 10_000.0

internal fun buyerVisiblePoint(
    latitude: Double,
    longitude: Double,
): GeoPoint = GeoPoint(roundBuyerCoordinate(latitude), roundBuyerCoordinate(longitude))

internal fun roundBuyerCoordinate(value: Double): Double =
    round(value * BUYER_COORDINATE_PRECISION_SCALE) / BUYER_COORDINATE_PRECISION_SCALE
