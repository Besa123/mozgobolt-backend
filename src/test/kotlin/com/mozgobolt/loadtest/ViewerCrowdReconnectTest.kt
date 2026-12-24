/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.loadtest

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ViewerCrowdReconnectTest {
    private val center = GeoPoint(47.4979, 19.0402)

    @Test
    fun `static viewer reopens on reconnect and replaces its map from the new snapshot`() =
        runBlocking {
            val api = ReconnectingLiveFeedApi()
            val buyer =
                BuyerAccount(
                    credentials = Credentials(1L, "buyer@example.invalid", "test-password", "test-token"),
                    home = center,
                    regionIndex = 0,
                    clientAddress = "127.0.0.2",
                )
            val viewer = Viewer(buyer, center)
            val observations = Channel<Observation>(Channel.UNLIMITED)
            val crowd =
                ViewerCrowd(
                    viewers = listOf(viewer),
                    apis = listOf(api),
                    sink = ObservationSink { observations.trySend(it) },
                    radiusKm = 5.0,
                    meanSession = null,
                    seed = 1,
                )
            val crowdJob = launch { crowd.run(Duration.ZERO) }

            try {
                withTimeout(2.seconds) { api.secondConnectionOpened.await() }

                val reconnectingWatch = assertNotNull(viewer.live.value)
                assertEquals(2, reconnectingWatch.sessionId)
                val oldMap = reconnectingWatch.map.value
                val oldVehicleAliases = oldMap.vehicles.keys
                assertTrue("alias-7" in oldVehicleAliases)

                api.allowSecondSnapshot.complete(Unit)
                withTimeout(2.seconds) { api.secondSnapshotApplied.await() }

                assertEquals(2, api.openedConnections.get())
                val live = assertNotNull(viewer.live.value)
                assertEquals(2, live.sessionId)
                val refreshedMap = live.map.value
                assertTrue(refreshedMap.vehicles.isEmpty())

                crowd.checkFinalMaps()
                val recorded = observations.drainAvailable()
                assertTrue(
                    recorded.any {
                        it is Observation.ViewerEventReceived &&
                            it.sessionId == 1 &&
                            it.event == LiveFeedEvent.Reconnect
                    },
                )
                assertFalse(
                    recorded.any {
                        it is Observation.ViewerEventReceived &&
                            it.sessionId == 1 &&
                            it.event is LiveFeedEvent.Closed
                    },
                )
                assertTrue(
                    recorded.any {
                        it is Observation.ViewerEventReceived &&
                            it.sessionId == 2 &&
                            it.event is LiveFeedEvent.Snapshot
                    },
                )
                assertTrue(recorded.any { it is Observation.MapChecked && it.sessionId == 2 })
            } finally {
                crowdJob.cancelAndJoin()
            }

            crowd.checkFinalMaps()
            assertTrue(
                observations.drainAvailable().any {
                    it is Observation.FunctionalFailure &&
                        it.message.contains("no open live connection at the final check")
                },
            )
        }

    private class ReconnectingLiveFeedApi : LiveFeedApi {
        override val nodeName = "node-a"

        val openedConnections = AtomicInteger()
        val secondConnectionOpened = CompletableDeferred<Unit>()
        val allowSecondSnapshot = CompletableDeferred<Unit>()
        val secondSnapshotApplied = CompletableDeferred<Unit>()

        override fun liveFeed(
            buyer: BuyerAccount,
            center: GeoPoint,
            radiusKm: Double,
        ): Flow<LiveFeedEvent> =
            flow {
                when (openedConnections.incrementAndGet()) {
                    1 -> {
                        emit(LiveFeedEvent.Connected(10.milliseconds))
                        emit(LiveFeedEvent.Snapshot(center, radiusKm, 20.milliseconds))
                        emit(
                            LiveFeedEvent.Location(
                                VehicleFix(
                                    vehicleAlias = "alias-7",
                                    position = center,
                                    recordedAt = Instant.EPOCH,
                                ),
                            ),
                        )
                        emit(LiveFeedEvent.Reconnect)
                        emit(LiveFeedEvent.Closed(cause = null))
                    }

                    2 -> {
                        emit(LiveFeedEvent.Connected(10.milliseconds))
                        secondConnectionOpened.complete(Unit)
                        allowSecondSnapshot.await()
                        emit(LiveFeedEvent.Snapshot(center, radiusKm, 20.milliseconds))
                        secondSnapshotApplied.complete(Unit)
                        awaitCancellation()
                    }

                    else -> {
                        error("viewer opened more than two connections")
                    }
                }
            }
    }

    private fun Channel<Observation>.drainAvailable(): List<Observation> =
        buildList {
            while (true) {
                val observation = tryReceive().getOrNull() ?: break
                add(observation)
            }
        }
}
