/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.domain.snapToCellCenter
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer

// The endpoint intentionally supports only nearby lookups; it has no nationwide feed.
internal const val DEFAULT_RADIUS_KM = 5.0
internal const val MAX_RADIUS_KM = 15.0
private val HTTP_RADIUS_TIERS_KM = doubleArrayOf(5.0, 10.0, 15.0)

private fun quantizeRadiusKm(radiusKm: Double): Double =
    HTTP_RADIUS_TIERS_KM.firstOrNull { radiusKm <= it } ?: HTTP_RADIUS_TIERS_KM.last()

internal const val SCOPE_NEARBY = "nearby"
private val defaultLiveCellIndexer: CellIndexer by lazy { H3CellIndexer() }

/** What a caller asked `GET /vehicle-tracking/live` for, already validated. */
internal sealed interface LiveRequest {
    data class Nearby(
        val latitude: Double,
        val longitude: Double,
        val radiusKm: Double,
    ) : LiveRequest

    data class Invalid(
        val reason: String,
    ) : LiveRequest
}

/**
 * Pure and deliberately decoupled from Ktor's `ApplicationCall`/`Parameters` — every argument is
 * the raw (possibly absent) query string value, so this is unit-testable without a Ktor test client.
 */
internal fun parseLiveRequest(
    scope: String?,
    lat: String?,
    lon: String?,
    radiusKm: String?,
    cellIndexer: CellIndexer = defaultLiveCellIndexer,
): LiveRequest {
    val resolvedScope = scope ?: SCOPE_NEARBY
    return if (resolvedScope == SCOPE_NEARBY) {
        parseNearbyRequest(
            lat = lat,
            lon = lon,
            radiusKmRaw = radiusKm,
            cellIndexer = cellIndexer,
        )
    } else {
        LiveRequest.Invalid("scope must be '$SCOPE_NEARBY', got '$resolvedScope'")
    }
}

private fun parseNearbyRequest(
    lat: String?,
    lon: String?,
    radiusKmRaw: String?,
    cellIndexer: CellIndexer,
): LiveRequest {
    val latitude =
        lat?.toDoubleOrNull() ?: return LiveRequest.Invalid("lat is required when scope=nearby (the default)")
    val longitude =
        lon?.toDoubleOrNull() ?: return LiveRequest.Invalid("lon is required when scope=nearby (the default)")
    val radiusKm =
        if (radiusKmRaw == null) {
            DEFAULT_RADIUS_KM
        } else {
            radiusKmRaw.toDoubleOrNull() ?: return LiveRequest.Invalid("radiusKm must be a number")
        }

    return when {
        latitude !in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE -> {
            LiveRequest.Invalid("lat must be between ${GeoBounds.MIN_LATITUDE} and ${GeoBounds.MAX_LATITUDE}")
        }

        longitude !in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE -> {
            LiveRequest.Invalid("lon must be between ${GeoBounds.MIN_LONGITUDE} and ${GeoBounds.MAX_LONGITUDE}")
        }

        !radiusKm.isFinite() -> {
            LiveRequest.Invalid("radiusKm must be finite")
        }

        radiusKm <= 0.0 || radiusKm > MAX_RADIUS_KM -> {
            LiveRequest.Invalid("radiusKm must be greater than 0 and at most $MAX_RADIUS_KM")
        }

        else -> {
            val snappedCenter = cellIndexer.snapToCellCenter(latitude, longitude)
            LiveRequest.Nearby(
                latitude = snappedCenter.latitude,
                longitude = snappedCenter.longitude,
                radiusKm = quantizeRadiusKm(radiusKm),
            )
        }
    }
}
