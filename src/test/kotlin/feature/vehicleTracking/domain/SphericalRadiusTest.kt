/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SphericalRadiusTest {
    @Test
    fun `precomputed radius checks agree with haversine across the globe`() {
        val centers =
            listOf(
                0.0 to 0.0,
                47.4979 to 19.0402,
                89.9 to 179.9,
                -45.0 to -179.95,
            )
        val radii = listOf(0.0, 0.1, 1.0, 5.0, 25.0)
        val random = Random(42)

        centers.forEach { (centerLatitude, centerLongitude) ->
            radii.forEach { radiusKm ->
                assertRadiusMatchesHaversine(centerLatitude, centerLongitude, radiusKm, random)
            }
        }
    }

    private fun assertRadiusMatchesHaversine(
        centerLatitude: Double,
        centerLongitude: Double,
        radiusKm: Double,
        random: Random,
    ) {
        val radius = SphericalRadius(centerLatitude, centerLongitude, radiusKm)
        val samples =
            buildList {
                repeat(100) {
                    add(random.nextDouble(-90.0, 90.0) to random.nextDouble(-180.0, 180.0))
                }
                for (bearing in 0..315 step 45) {
                    val boundaryDistances =
                        listOf(
                            (radiusKm - 0.001).coerceAtLeast(0.0),
                            radiusKm,
                            radiusKm + 0.001,
                        )
                    for (distance in boundaryDistances) {
                        add(destinationPoint(centerLatitude, centerLongitude, distance, bearing.toDouble()))
                    }
                }
            }

        samples.forEach { (latitude, longitude) ->
            val expected = haversineKm(centerLatitude, centerLongitude, latitude, longitude) <= radiusKm
            assertEquals(
                expected,
                radius.contains(SphericalPoint.fromDegrees(latitude, longitude)),
                "center=($centerLatitude,$centerLongitude), point=($latitude,$longitude), radius=$radiusKm",
            )
        }
    }

    @Test
    fun `contains matches independently precomputed geodesic distances without calling haversine`() {
        // Equator 1 degree of longitude on WGS84 mean sphere (R = 6371.0 km) is pi/180 * 6371.0 = 111.1949 km.
        val equatorOneDegree = SphericalPoint.fromDegrees(0.0, 1.0)
        assertTrue(SphericalRadius(0.0, 0.0, 111.3).contains(equatorOneDegree))
        assertFalse(SphericalRadius(0.0, 0.0, 111.1).contains(equatorOneDegree))

        // Budapest Deak Ferenc ter (47.4979, 19.0540) to Heroes' Square (47.5149, 19.0778) is ~2.60 km.
        val heroesSquare = SphericalPoint.fromDegrees(47.5149, 19.0778)
        assertTrue(SphericalRadius(47.4979, 19.0540, 2.7).contains(heroesSquare))
        assertFalse(SphericalRadius(47.4979, 19.0540, 2.5).contains(heroesSquare))

        // Antimeridian crossing: (0.0, 179.9) to (0.0, -179.9) is 0.2 degrees = ~22.24 km.
        val acrossDateLine = SphericalPoint.fromDegrees(0.0, -179.9)
        assertTrue(SphericalRadius(0.0, 179.9, 22.4).contains(acrossDateLine))
        assertFalse(SphericalRadius(0.0, 179.9, 22.1).contains(acrossDateLine))
    }

    @Test
    fun `invalid and globe-sized radii preserve haversine comparison behavior`() {
        val point = SphericalPoint.fromDegrees(47.4979, 19.0402)

        assertFalse(SphericalRadius(47.4979, 19.0402, Double.NaN).contains(point))
        assertFalse(SphericalRadius(47.4979, 19.0402, -1.0).contains(point))
        assertTrue(SphericalRadius(47.4979, 19.0402, Double.POSITIVE_INFINITY).contains(point))
        assertTrue(SphericalRadius(47.4979, 19.0402, PI * EARTH_RADIUS_KM).contains(point))
    }

    private fun destinationPoint(
        latitude: Double,
        longitude: Double,
        distanceKm: Double,
        bearingDegrees: Double,
    ): Pair<Double, Double> {
        val angularDistance = distanceKm / EARTH_RADIUS_KM
        val bearing = Math.toRadians(bearingDegrees)
        val latitudeRadians = Math.toRadians(latitude)
        val longitudeRadians = Math.toRadians(longitude)
        val destinationLatitude =
            asin(
                sin(latitudeRadians) * cos(angularDistance) +
                    cos(latitudeRadians) * sin(angularDistance) * cos(bearing),
            )
        val destinationLongitude =
            longitudeRadians +
                atan2(
                    sin(bearing) * sin(angularDistance) * cos(latitudeRadians),
                    cos(angularDistance) - sin(latitudeRadians) * sin(destinationLatitude),
                )
        val longitudeDegrees = (Math.toDegrees(destinationLongitude) + 540.0) % 360.0 - 180.0
        return Math.toDegrees(destinationLatitude) to longitudeDegrees
    }
}
