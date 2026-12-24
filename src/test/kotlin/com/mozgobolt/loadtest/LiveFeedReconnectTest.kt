/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.loadtest

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class LiveFeedReconnectTest {
    @Test
    fun `a reconnect signal ends the old feed before its close is classified as unexpected`() =
        runBlocking {
            val events =
                listOf(
                    LiveFeedEvent.Connected(10.milliseconds),
                    LiveFeedEvent.Snapshot(GeoPoint(47.0, 19.0), radiusKm = 5.0, latency = 20.milliseconds),
                    LiveFeedEvent.Reconnect,
                    LiveFeedEvent.Closed(cause = null),
                )
            val observed = mutableListOf<LiveFeedEvent>()

            val reconnectRequested = events.asFlow().collectUntilReconnect(observed::add)

            assertTrue(reconnectRequested)
            assertEquals(events.dropLast(1), observed)
        }

    @Test
    fun `a normal close does not request a reconnect`() =
        runBlocking {
            val events =
                listOf(
                    LiveFeedEvent.Connected(10.milliseconds),
                    LiveFeedEvent.Closed(cause = null),
                )
            val observed = mutableListOf<LiveFeedEvent>()

            val reconnectRequested = events.asFlow().collectUntilReconnect(observed::add)

            assertFalse(reconnectRequested)
            assertEquals(events, observed)
        }
}
