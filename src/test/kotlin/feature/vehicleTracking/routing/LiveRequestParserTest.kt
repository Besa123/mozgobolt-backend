/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.snapToCellCenter
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LiveRequestParserTest {
    private val h3Indexer = H3CellIndexer()

    @Test
    fun `no scope at all defaults to nearby, same as scope=nearby explicitly`() {
        val implicit = parseLiveRequest(scope = null, lat = "47.4979", lon = "19.0402", radiusKm = null)
        val explicit = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = null)

        assertEquals(implicit, explicit)
        assertIs<LiveRequest.Nearby>(implicit)
    }

    @Test
    fun `scope=nearby with valid coordinates and no radius falls back to the default radius`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = null)

        val nearby = assertIs<LiveRequest.Nearby>(result)
        val expectedCenter = h3Indexer.snapToCellCenter(47.4979, 19.0402)
        assertEquals(expectedCenter.latitude, nearby.latitude)
        assertEquals(expectedCenter.longitude, nearby.longitude)
        assertEquals(DEFAULT_RADIUS_KM, nearby.radiusKm)
    }

    @Test
    fun `scope=nearby with an explicit radius uses it`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = "10")

        assertEquals(10.0, assertIs<LiveRequest.Nearby>(result).radiusKm)
    }

    @Test
    fun `nearby snaps to the H3 res-7 cell center while rounding the radius up to the next tier`() {
        val result = parseLiveRequest(scope = null, lat = "47.83512", lon = "22.12834", radiusKm = "6")
        val expectedCenter = h3Indexer.snapToCellCenter(47.83512, 22.12834)

        assertEquals(
            LiveRequest.Nearby(
                latitude = expectedCenter.latitude,
                longitude = expectedCenter.longitude,
                radiusKm = 10.0,
            ),
            result,
        )
    }

    @Test
    fun `a supplied nonnumeric or blank radius is not treated as an omitted radius`() {
        for (invalidRadius in listOf("not-a-number", "")) {
            val result = parseLiveRequest(scope = null, lat = "47.4979", lon = "19.0402", radiusKm = invalidRadius)
            assertIs<LiveRequest.Invalid>(result)
        }
    }

    @Test
    fun `scope=all is rejected rather than exposing the nationwide feed`() {
        val result = parseLiveRequest(scope = "all", lat = null, lon = null, radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `an unrecognized scope is invalid`() {
        val result = parseLiveRequest(scope = "everywhere", lat = null, lon = null, radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `missing lat is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = null, lon = "19.0402", radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `missing lon is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = null, radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a non-numeric lat is invalid, same as a missing one`() {
        val result = parseLiveRequest(scope = "nearby", lat = "not-a-number", lon = "19.0402", radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a latitude outside the -90 to 90 range is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = "90.1", lon = "19.0402", radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a longitude outside the -180 to 180 range is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "180.1", radiusKm = null)

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a zero radius is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = "0")

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a negative radius is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = "-1")

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a not-finite radius is invalid`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = "NaN")

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a radius over the max is invalid`() {
        val result =
            parseLiveRequest(
                scope = "nearby",
                lat = "47.4979",
                lon = "19.0402",
                radiusKm = (MAX_RADIUS_KM + 0.1).toString(),
            )

        assertIs<LiveRequest.Invalid>(result)
    }

    @Test
    fun `a radius exactly at the max is valid`() {
        val result =
            parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = MAX_RADIUS_KM.toString())

        assertIs<LiveRequest.Nearby>(result)
    }

    @Test
    fun `micro-jittered coordinates in the same H3 res-7 cell collapse to the same snapped center`() {
        val base = assertIs<LiveRequest.Nearby>(parseLiveRequest(null, "47.497900", "19.040200", null))
        val jitteredA = assertIs<LiveRequest.Nearby>(parseLiveRequest(null, "47.497912", "19.040215", null))
        val jitteredB = assertIs<LiveRequest.Nearby>(parseLiveRequest(null, "47.497889", "19.040188", null))

        assertEquals(base, jitteredA)
        assertEquals(base, jitteredB)
        assertEquals(7, H3CellIndexer.DEFAULT_RESOLUTION)
    }

    @Test
    fun `negative zero coordinates normalize to positive zero`() {
        val negZeroH3 = assertIs<LiveRequest.Nearby>(parseLiveRequest(null, "-0.0", "-0.0", null))
        val posZeroH3 = assertIs<LiveRequest.Nearby>(parseLiveRequest(null, "0.0", "0.0", null))
        assertEquals(posZeroH3, negZeroH3)

        val negativeZeroIndexer =
            object : CellIndexer {
                override fun cellFor(
                    latitude: Double,
                    longitude: Double,
                ): CellId = CellId("zero")

                override fun cellsWithin(
                    latitude: Double,
                    longitude: Double,
                    radiusKm: Double,
                ): Set<CellId> = setOf(CellId("zero"))

                override fun centerOf(cellId: CellId): GeoPoint = GeoPoint(-0.0, -0.0)
            }
        val normalized =
            assertIs<LiveRequest.Nearby>(
                parseLiveRequest(
                    scope = null,
                    lat = "-0.0",
                    lon = "-0.0",
                    radiusKm = null,
                    cellIndexer = negativeZeroIndexer,
                ),
            )
        assertEquals(0.0.toBits(), normalized.latitude.toBits())
        assertEquals(0.0.toBits(), normalized.longitude.toBits())
    }

    @Test
    fun `extreme valid coordinate bounds remain within GeoBounds after snapping`() {
        val extremes =
            listOf(
                "-90.0" to "-180.0",
                "90.0" to "180.0",
                "-90.0" to "180.0",
                "90.0" to "-180.0",
            )
        for ((lat, lon) in extremes) {
            val nearby = assertIs<LiveRequest.Nearby>(parseLiveRequest(null, lat, lon, null))
            assertTrue(nearby.latitude in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE)
            assertTrue(nearby.longitude in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE)
        }
    }
}
