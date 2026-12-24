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
        vehicleId: Long,
        latitude: Double = 47.0,
    ) = VehicleFix(vehicleId, GeoPoint(latitude, 19.0), Instant.EPOCH)

    @Test
    fun `a location adds the pin and a newer one replaces it`() {
        val map =
            LiveMapState.EMPTY
                .apply(LiveFeedEvent.Location(fix(1L, 47.0)))
                .apply(LiveFeedEvent.Location(fix(2L)))
                .apply(LiveFeedEvent.Location(fix(1L, 47.5)))

        assertEquals(setOf(1L, 2L), map.vehicles.keys)
        assertEquals(
            47.5,
            map.vehicles
                .getValue(1L)
                .position.latitude,
        )
    }

    @Test
    fun `an offline event removes the pin and unknown vehicles are ignored`() {
        val map = LiveMapState.EMPTY.apply(LiveFeedEvent.Location(fix(1L)))

        assertEquals(emptySet(), map.apply(LiveFeedEvent.Offline(1L)).vehicles.keys)
        assertEquals(setOf(1L), map.apply(LiveFeedEvent.Offline(99L)).vehicles.keys)
    }

    @Test
    fun `a snapshot replaces the map instead of retaining stale pins`() {
        val map =
            LiveMapState.EMPTY
                .apply(LiveFeedEvent.Location(fix(1L)))
                .apply(LiveFeedEvent.Location(fix(2L)))

        assertEquals(
            setOf(3L),
            map
                .apply(LiveFeedEvent.Snapshot(GeoPoint(47.0, 19.0), radiusKm = 5.0, latency = 20.milliseconds))
                .apply(LiveFeedEvent.Location(fix(3L)))
                .vehicles
                .keys,
        )
    }

    @Test
    fun `events that do not change the map return the same state`() {
        val map = LiveMapState.EMPTY.apply(LiveFeedEvent.Location(fix(1L)))

        assertSame(map, map.apply(LiveFeedEvent.Reconnect))
        assertSame(map, map.apply(LiveFeedEvent.Rejected(429)))
    }
}
