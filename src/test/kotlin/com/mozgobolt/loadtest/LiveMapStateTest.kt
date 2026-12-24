/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.loadtest

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

class LiveMapStateTest {
    private fun fix(
        vehicleAlias: String,
        latitude: Double = 47.0,
    ) = VehicleFix(vehicleAlias, GeoPoint(latitude, 19.0), Instant.EPOCH)

    @Test
    fun `a location adds the pin and a newer one replaces it`() {
        val map =
            LiveMapState.EMPTY
                .apply(LiveFeedEvent.Location(fix("a1", 47.0)))
                .apply(LiveFeedEvent.Location(fix("a2")))
                .apply(LiveFeedEvent.Location(fix("a1", 47.5)))

        assertEquals(setOf("a1", "a2"), map.vehicles.keys)
        assertEquals(
            47.5,
            map.vehicles
                .getValue("a1")
                .position.latitude,
        )
    }

    @Test
    fun `an offline event removes the pin and unknown vehicles are ignored`() {
        val map = LiveMapState.EMPTY.apply(LiveFeedEvent.Location(fix("a1")))

        assertEquals(emptySet(), map.apply(LiveFeedEvent.Offline("a1")).vehicles.keys)
        assertEquals(setOf("a1"), map.apply(LiveFeedEvent.Offline("a99")).vehicles.keys)
    }

    @Test
    fun `a snapshot replaces the map instead of retaining stale pins`() {
        val map =
            LiveMapState.EMPTY
                .apply(LiveFeedEvent.Location(fix("a1")))
                .apply(LiveFeedEvent.Location(fix("a2")))

        assertEquals(
            setOf("a3"),
            map
                .apply(LiveFeedEvent.Snapshot(GeoPoint(47.0, 19.0), radiusKm = 5.0, latency = 20.milliseconds))
                .apply(LiveFeedEvent.Location(fix("a3")))
                .vehicles
                .keys,
        )
    }

    @Test
    fun `events that do not change the map return the same state`() {
        val map = LiveMapState.EMPTY.apply(LiveFeedEvent.Location(fix("a1")))

        assertSame(map, map.apply(LiveFeedEvent.Reconnect))
        assertSame(map, map.apply(LiveFeedEvent.Rejected(429)))
    }
}
