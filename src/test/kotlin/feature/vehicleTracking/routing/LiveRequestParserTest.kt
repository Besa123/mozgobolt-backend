/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class LiveRequestParserTest {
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
        assertEquals(47.4979, nearby.latitude)
        assertEquals(19.0402, nearby.longitude)
        assertEquals(DEFAULT_RADIUS_KM, nearby.radiusKm)
    }

    @Test
    fun `scope=nearby with an explicit radius uses it`() {
        val result = parseLiveRequest(scope = "nearby", lat = "47.4979", lon = "19.0402", radiusKm = "10")

        assertEquals(10.0, assertIs<LiveRequest.Nearby>(result).radiusKm)
    }

    @Test
    fun `nearby preserves the chosen center while rounding the radius up to the next tier`() {
        val result = parseLiveRequest(scope = null, lat = "47.83512", lon = "22.12834", radiusKm = "6")

        assertEquals(LiveRequest.Nearby(latitude = 47.83512, longitude = 22.12834, radiusKm = 10.0), result)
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
}
