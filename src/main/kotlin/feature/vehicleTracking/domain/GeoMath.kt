/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal const val EARTH_RADIUS_KM = 6371.0088

/** Unit-sphere coordinates let one location update be compared cheaply with many map circles. */
internal class SphericalPoint private constructor(
    private val x: Double,
    private val y: Double,
    private val z: Double,
    internal val latitude: Double,
    internal val longitude: Double,
) {
    internal val isFinite: Boolean
        get() = x.isFinite() && y.isFinite() && z.isFinite()

    internal fun squaredChordDistance(other: SphericalPoint): Double {
        val dx = x - other.x
        val dy = y - other.y
        val dz = z - other.z
        return dx * dx + dy * dy + dz * dz
    }

    companion object {
        internal fun fromDegrees(
            latitude: Double,
            longitude: Double,
        ): SphericalPoint {
            val latitudeRadians = Math.toRadians(latitude)
            val longitudeRadians = Math.toRadians(longitude)
            val cosineLatitude = cos(latitudeRadians)
            return SphericalPoint(
                x = cosineLatitude * cos(longitudeRadians),
                y = cosineLatitude * sin(longitudeRadians),
                z = sin(latitudeRadians),
                latitude = latitude,
                longitude = longitude,
            )
        }
    }
}

/**
 * A great-circle radius predicate. Its squared-chord comparison is equivalent to Haversine
 * distance on the unit sphere, but avoids per-candidate trigonometry and inverse trig.
 */
internal class SphericalRadius(
    latitude: Double,
    longitude: Double,
    private val radiusKm: Double,
) {
    private val center = SphericalPoint.fromDegrees(latitude, longitude)
    private val maximumChordDistanceSquared =
        4 * sin(radiusKm / (2 * EARTH_RADIUS_KM)).let { sine -> sine * sine }

    // Chord and Haversine formulas round differently; resolve points near the cutoff with the old predicate.
    private val boundaryTolerance = maxOf(1e-24, maximumChordDistanceSquared * 1e-10)

    fun contains(point: SphericalPoint): Boolean {
        if (radiusKm.isNaN() || radiusKm < 0.0) return false
        if (!center.isFinite || !point.isFinite) return false
        if (radiusKm >= PI * EARTH_RADIUS_KM) return true
        val distanceDifference = center.squaredChordDistance(point) - maximumChordDistanceSquared
        if (abs(distanceDifference) <= boundaryTolerance) {
            return haversineKm(
                lat1 = center.latitude,
                lon1 = center.longitude,
                lat2 = point.latitude,
                lon2 = point.longitude,
            ) <= radiusKm
        }
        return distanceDifference < 0.0
    }
}

/**
 * Great-circle distance between two points, in kilometers (Haversine formula). Not worth a
 * dependency — this is the one calculation both [GpsPlausibility] and any future "nearest
 * vehicles to me" feature need, and it's a fixed, well-known formula, not something that benefits
 * from a geospatial library the way H3's cell indexing does.
 */
fun haversineKm(
    lat1: Double,
    lon1: Double,
    lat2: Double,
    lon2: Double,
): Double {
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a =
        sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
    val c = 2 * atan2(sqrt(a), sqrt(1 - a))
    return EARTH_RADIUS_KM * c
}
