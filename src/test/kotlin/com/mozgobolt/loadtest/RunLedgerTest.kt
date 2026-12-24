/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.loadtest

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class RunLedgerTest {
    private val center = GeoPoint(47.4979, 19.0402)
    private val nearby = center.movedBy(1.0, 0.0)
    private val faraway = center.movedBy(9.0, 0.0)
    private val start = TimeSource.Monotonic.markNow()
    private val description =
        RunDescription(
            profile = "test",
            durationSeconds = 30,
            trucks = 1,
            viewers = 1,
            appNodes = 1,
            viewersPerNode = mapOf("node-a" to 1),
            radiusKm = 5.0,
            truckIntervalSeconds = 5.0,
            batchesPerInterval = 1,
            pointsPerBatch = 1,
            viewerSessionSeconds = 0,
            viewerConnectRampUpSeconds = 5,
            loginBurst = false,
            synchronizeTrucks = false,
            seed = 1,
        )

    private val ledger = RunLedger()

    private fun markAt(offsetMillis: Long) = start + offsetMillis.milliseconds

    private fun connectViewer(sessionId: Int = 1) {
        ledger.record(Observation.ViewerConnecting(sessionId, center, 5.0, markAt(0)))
        ledger.record(Observation.ViewerEventReceived(sessionId, LiveFeedEvent.Connected(2.milliseconds), markAt(0)))
        recordSnapshot(sessionId, "node-a")
    }

    private fun connectViewer(
        sessionId: Int,
        nodeName: String,
    ) {
        ledger.record(
            Observation.ViewerConnecting(
                sessionId = sessionId,
                center = center,
                radiusKm = 5.0,
                at = markAt(0),
                nodeName = nodeName,
            ),
        )
        ledger.record(
            Observation.ViewerEventReceived(
                sessionId = sessionId,
                event = LiveFeedEvent.Connected(2.milliseconds),
                at = markAt(0),
                nodeName = nodeName,
            ),
        )
        recordSnapshot(sessionId, nodeName)
    }

    private fun recordSnapshot(
        sessionId: Int,
        nodeName: String,
    ) {
        ledger.record(
            Observation.ViewerEventReceived(
                sessionId = sessionId,
                event = LiveFeedEvent.Snapshot(center, radiusKm = 5.0, latency = 250.milliseconds),
                at = markAt(250),
                nodeName = nodeName,
            ),
        )
    }

    private fun point(
        position: GeoPoint,
        second: Long,
    ) = TelemetryPoint(position.latitude, position.longitude, Instant.EPOCH.plusSeconds(second))

    private fun accept(
        vehicleId: Long,
        position: GeoPoint,
        second: Long,
        sentAtMillis: Long,
        status: Int = 202,
    ): TelemetryPoint =
        point(position, second).also {
            ledger.record(Observation.TelemetrySent(vehicleId, listOf(it), markAt(sentAtMillis)))
            ledger.record(Observation.TelemetryAcknowledged(vehicleId, status))
        }

    private fun received(
        vehicleAlias: String,
        position: GeoPoint,
        second: Long,
        atMillis: Long,
        sessionId: Int = 1,
    ) {
        val fix = VehicleFix(vehicleAlias, position, Instant.EPOCH.plusSeconds(second))
        ledger.record(Observation.ViewerEventReceived(sessionId, LiveFeedEvent.Location(fix), markAt(atMillis)))
    }

    private fun received(
        vehicleId: Long,
        position: GeoPoint,
        second: Long,
        atMillis: Long,
        sessionId: Int = 1,
    ) {
        received("alias-$vehicleId", position, second, atMillis, sessionId)
    }

    private fun report() = ledger.report(description)

    @Test
    fun `a nine kilometer pin is valid when a six kilometer request uses the ten kilometer tier`() {
        ledger.record(Observation.ViewerConnecting(1, center, 6.0, markAt(0)))
        ledger.record(Observation.ViewerEventReceived(1, LiveFeedEvent.Connected(2.milliseconds), markAt(0)))
        val snapshot = LiveFeedEvent.Snapshot(center, radiusKm = 10.0, latency = 20.milliseconds)
        ledger.record(Observation.ViewerEventReceived(1, snapshot, markAt(20)))

        received(7L, faraway, second = 1, atMillis = 100)

        assertEquals(0, report().liveFeed.outsideRadiusEvents)
        assertEquals(20.0, report().requests.getValue(RunLedger.SSE_SNAPSHOT).p50Ms, absoluteTolerance = 0.05)
    }

    @Test
    fun `a snapshot for the wrong tier fails the run instead of trusting its area`() {
        ledger.record(Observation.ViewerConnecting(1, center, 6.0, markAt(0)))
        ledger.record(Observation.ViewerEventReceived(1, LiveFeedEvent.Connected(2.milliseconds), markAt(0)))
        val snapshot = LiveFeedEvent.Snapshot(center, radiusKm = 15.0, latency = 20.milliseconds)

        ledger.record(Observation.ViewerEventReceived(1, snapshot, markAt(20)))

        val failures = report().functionalFailures
        assertTrue("snapshot area differs from the requested center or effective radius tier" in failures)
    }

    @Test
    fun `a live delivery is matched to its send time and counted against what was expected`() {
        connectViewer()
        accept(vehicleId = 7L, position = nearby, second = 1, sentAtMillis = 1_000)
        received(7L, nearby, second = 1, atMillis = 1_025)

        val live = report().liveFeed

        assertEquals(1L, live.expectedLiveDeliveries)
        assertEquals(1L, live.observedLiveDeliveries)
        assertEquals(1.0, live.liveDeliveryRatio)
        assertEquals(25.0, live.deliveryLatency.p50Ms, absoluteTolerance = 25 * 0.025)
        assertTrue(report().passed)
    }

    @Test
    fun `batch delivery ratio expects only its final in-radius point`() {
        connectViewer()
        val points =
            listOf(
                point(nearby, 1),
                point(nearby, 2),
                point(nearby, 3),
            )
        ledger.record(Observation.TelemetrySent(vehicleId = 7L, points = points, sentAt = markAt(1_000)))
        ledger.record(Observation.TelemetryAcknowledged(vehicleId = 7L, status = 202))
        received(vehicleId = 7L, position = nearby, second = 3, atMillis = 1_025)

        val live = report().liveFeed

        assertEquals(1L, live.expectedLiveDeliveries)
        assertEquals(1L, live.observedLiveDeliveries)
        assertEquals(1.0, live.liveDeliveryRatio)
    }

    @Test
    fun `report records peak successfully connected live maps`() {
        ledger.record(Observation.ViewerConnecting(1, center, 5.0, markAt(0)))
        assertEquals(0, report().liveFeed.peakConcurrentConnections, "a pending handshake is not connected")
        ledger.record(Observation.ViewerEventReceived(1, LiveFeedEvent.Connected(2.milliseconds), markAt(1)))
        ledger.record(Observation.ViewerConnecting(2, center, 5.0, markAt(2)))
        ledger.record(Observation.ViewerEventReceived(2, LiveFeedEvent.Connected(2.milliseconds), markAt(3)))
        ledger.record(Observation.ViewerLeft(1))
        ledger.record(Observation.ViewerConnecting(3, center, 5.0, markAt(4)))
        ledger.record(Observation.ViewerEventReceived(3, LiveFeedEvent.Connected(2.milliseconds), markAt(5)))

        assertEquals(2, report().liveFeed.peakConcurrentConnections)
    }

    @Test
    fun `static viewer run fails if configured connections never become concurrent`() {
        connectViewer()

        ledger.requirePeakConcurrentConnections(mapOf("node-a" to 2))

        assertEquals(
            1,
            report().functionalFailures.getValue(
                "only 1 of 2 requested live connections were open concurrently on node-a",
            ),
        )
    }

    @Test
    fun `a connected empty map is not ready without a snapshot`() {
        ledger.record(Observation.ViewerConnecting(1, center, 5.0, markAt(0)))
        ledger.record(Observation.ViewerEventReceived(1, LiveFeedEvent.Connected(2.milliseconds), markAt(1)))

        ledger.record(Observation.MapChecked(sessionId = 1, phase = CheckPhase.FINAL, map = LiveMapState.EMPTY))

        assertTrue("final map check: the stream never delivered a valid snapshot" in report().functionalFailures)
    }

    @Test
    fun `a valid empty snapshot passes the final map check`() {
        connectViewer()

        ledger.record(Observation.MapChecked(sessionId = 1, phase = CheckPhase.FINAL, map = LiveMapState.EMPTY))

        assertTrue(report().passed)
    }

    @Test
    fun `the final map fails if a visible van still shows its earlier position`() {
        connectViewer()
        val moved = center.movedBy(2.0, 0.0)
        accept(vehicleId = 7L, position = nearby, second = 1, sentAtMillis = 1_000)
        accept(vehicleId = 7L, position = moved, second = 2, sentAtMillis = 2_000)
        val stalePin = VehicleFix("alias-7", nearby, Instant.EPOCH.plusSeconds(1))

        ledger.record(
            Observation.MapChecked(
                sessionId = 1,
                phase = CheckPhase.FINAL,
                map = LiveMapState(mapOf("alias-7" to stalePin)),
            ),
        )

        val failures = report().functionalFailures
        assertTrue("final map check: a visible van is not at its latest accepted position" in failures)
    }

    @Test
    fun `the final map tolerates coordinate rounding on a visible pin`() {
        connectViewer()
        val point = accept(vehicleId = 7L, position = nearby, second = 1, sentAtMillis = 1_000)
        val roundedPin = VehicleFix("alias-7", nearby.movedBy(0.005, 0.0), point.recordedAt)
        val map = LiveMapState(mapOf("alias-7" to roundedPin))

        ledger.record(Observation.MapChecked(sessionId = 1, phase = CheckPhase.FINAL, map = map))

        assertTrue(report().passed)
    }

    @Test
    fun `static multi-node run records and requires concurrent connections on each node`() {
        connectViewer(sessionId = 1, nodeName = "node-a")
        connectViewer(sessionId = 2, nodeName = "node-b")

        ledger.requirePeakConcurrentConnections(mapOf("node-a" to 1, "node-b" to 1))

        val liveFeed = report().liveFeed
        assertEquals(mapOf("node-a" to 1, "node-b" to 1), liveFeed.connectedConnectionsByNode)
        assertEquals(mapOf("node-a" to 1, "node-b" to 1), liveFeed.peakConcurrentConnectionsByNode)
    }

    @Test
    fun `multi-node telemetry reports and requires posts to both app instances`() {
        ledger.record(
            Observation.RequestCompleted(
                name = LiveApi.TELEMETRY_POST,
                status = 202,
                latency = 10.milliseconds,
                nodeName = "node-a",
            ),
        )
        ledger.record(
            Observation.RequestCompleted(
                name = LiveApi.TELEMETRY_POST,
                status = 202,
                latency = 12.milliseconds,
                nodeName = "node-b",
            ),
        )

        ledger.requireTelemetryPostsByNode(listOf("node-a", "node-b"))

        assertEquals(
            mapOf("node-a" to 1, "node-b" to 1),
            report().telemetryPostsByNode,
        )
    }

    @Test
    fun `run fails if a sent telemetry batch has no completed response`() {
        ledger.record(
            Observation.TelemetrySent(
                vehicleId = 7L,
                points = listOf(point(nearby, second = 1)),
                sentAt = markAt(1_000),
            ),
        )

        ledger.verifyAllTelemetryAcknowledged()

        assertEquals(
            1,
            report().functionalFailures["1 telemetry batch(es) were sent but never acknowledged"],
        )
    }

    @Test
    fun `coalesced intermediate positions warn while final map convergence passes`() {
        connectViewer()
        accept(vehicleId = 7L, position = nearby, second = 1, sentAtMillis = 1_000)
        accept(vehicleId = 7L, position = nearby, second = 2, sentAtMillis = 2_000)
        received(vehicleId = 7L, position = nearby, second = 2, atMillis = 2_025)
        ledger.record(
            Observation.MapChecked(
                sessionId = 1,
                phase = CheckPhase.FINAL,
                map = LiveMapState(mapOf("alias-7" to VehicleFix("alias-7", nearby, Instant.EPOCH.plusSeconds(2)))),
            ),
        )

        val report = report()

        assertEquals(2L, report.liveFeed.expectedLiveDeliveries)
        assertEquals(1L, report.liveFeed.observedLiveDeliveries)
        assertEquals(0.5, report.liveFeed.liveDeliveryRatio)
        assertTrue(report.passed, "intermediate vehicle positions may be coalesced when the final map converges")
        assertTrue(report.warnings.any { "coalesced under backpressure" in it })
    }

    @Test
    fun `points sent before the subscription had settled are not expected deliveries`() {
        connectViewer()
        accept(vehicleId = 7L, position = nearby, second = 1, sentAtMillis = 100)
        accept(vehicleId = 8L, position = faraway, second = 1, sentAtMillis = 2_000)

        assertEquals(
            0L,
            report().liveFeed.expectedLiveDeliveries,
            "the first is too early, the second is out of radius",
        )
    }

    @Test
    fun `an event outside the requested radius is a functional failure`() {
        connectViewer()
        accept(vehicleId = 7L, position = faraway, second = 1, sentAtMillis = 1_000)
        received(7L, faraway, second = 1, atMillis = 1_020)

        val report = report()

        assertEquals(1, report.liveFeed.outsideRadiusEvents)
        assertTrue("live event outside the requested radius" in report.functionalFailures)
    }

    @Test
    fun `a final map check flags a missing in-radius vehicle and a shown out-of-radius vehicle`() {
        connectViewer()
        accept(vehicleId = 1L, position = nearby, second = 1, sentAtMillis = 1_000)
        accept(vehicleId = 2L, position = faraway, second = 1, sentAtMillis = 1_000)
        val phantomMap =
            LiveMapState(mapOf("alias-2" to VehicleFix("alias-2", faraway, Instant.EPOCH)))

        ledger.record(Observation.MapChecked(1, CheckPhase.FINAL, phantomMap))

        val failures = report().functionalFailures.keys

        assertEquals(2, failures.size)
        assertTrue(failures.any { it.startsWith("FINAL map check: an in-radius vehicle is missing") })
        assertTrue(failures.any { it.startsWith("FINAL map check: an out-of-radius vehicle is shown") })
    }

    @Test
    fun `an unknown vehicle in a map is reported instead of crashing diagnostics`() {
        connectViewer()
        val unknownVehicle = VehicleFix("alias-99", nearby, Instant.EPOCH)

        ledger.record(
            Observation.MapChecked(
                sessionId = 1,
                phase = CheckPhase.FINAL,
                map = LiveMapState(mapOf(unknownVehicle.vehicleAlias to unknownVehicle)),
            ),
        )

        val failures = report().functionalFailures.keys
        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("no accepted telemetry in this run"))
    }

    @Test
    fun `a server-requested reconnect can be followed by a fresh connected session`() {
        connectViewer(sessionId = 1)
        ledger.record(
            Observation.ViewerEventReceived(
                sessionId = 1,
                event = LiveFeedEvent.Reconnect,
                at = markAt(100),
            ),
        )
        ledger.record(Observation.ViewerLeft(sessionId = 1))
        connectViewer(sessionId = 2)

        assertTrue(report().passed)
        assertEquals(2, report().liveFeed.sessionsOpened)
        assertEquals(1, report().liveFeed.peakConcurrentConnections)
    }

    @Test
    fun `a settled map check tolerates a vehicle sitting on the radius edge`() {
        connectViewer()
        val onTheEdge = center.movedBy(4.95, 90.0)
        accept(vehicleId = 1L, position = onTheEdge, second = 1, sentAtMillis = 1_000)

        ledger.record(Observation.MapChecked(1, CheckPhase.SETTLED, LiveMapState.EMPTY))

        assertTrue(report().passed, "a vehicle within the margin of the edge may have just crossed it")
    }

    @Test
    fun `a map that matches the fleet passes both checks`() {
        connectViewer()
        accept(vehicleId = 1L, position = nearby, second = 1, sentAtMillis = 1_000)
        val map = LiveMapState(mapOf("alias-1" to VehicleFix("alias-1", nearby, Instant.EPOCH)))

        ledger.record(Observation.MapChecked(1, CheckPhase.SETTLED, map))
        ledger.record(Observation.MapChecked(1, CheckPhase.FINAL, map))

        assertTrue(report().passed)
    }

    @Test
    fun `rejections, dropped streams, and refused telemetry are reported as failures`() {
        connectViewer(sessionId = 1)
        ledger.record(Observation.ViewerConnecting(2, center, 5.0, markAt(0)))
        ledger.record(Observation.ViewerEventReceived(2, LiveFeedEvent.Rejected(429), markAt(1)))
        ledger.record(Observation.ViewerEventReceived(1, LiveFeedEvent.Closed(cause = null), markAt(2)))
        accept(vehicleId = 1L, position = nearby, second = 1, sentAtMillis = 1_000, status = 500)

        val report = report()

        assertEquals(
            setOf(
                "live connection rejected (non-200)",
                "live stream ended without the client closing it",
                "telemetry batch was not accepted with HTTP 202",
            ),
            report.functionalFailures.keys,
        )
        assertEquals(1, report.httpStatuses["sse.connect:429"])
    }

    @Test
    fun `a saturated load generator is called out because it would inflate every latency`() {
        ledger.record(Observation.GeneratorLag(LagSource.SCHEDULER, 2.seconds))

        assertTrue(report().warnings.any { "generator itself is saturated" in it })
    }

    @Test
    fun `per-truck cadence is warned when p95 tick lag exceeds the configured interval`() {
        ledger.record(Observation.GeneratorLag(LagSource.TRUCK_TICK, 6.seconds))

        assertTrue(report().warnings.any { "Per-truck telemetry tick lag p95" in it })
    }

    @Test
    fun `per-truck cadence at the configured interval does not trigger a warning`() {
        ledger.record(Observation.GeneratorLag(LagSource.TRUCK_TICK, 5.seconds))

        assertTrue(report().warnings.none { "Per-truck telemetry tick lag p95" in it })
    }

    @Test
    fun `per-truck cadence uses the request interval for multi-batch profiles`() {
        ledger.record(Observation.GeneratorLag(LagSource.TRUCK_TICK, 3.seconds))

        assertTrue(report().warnings.none { "Per-truck telemetry tick lag p95" in it })
        assertTrue(
            ledger
                .report(description.copy(batchesPerInterval = 2))
                .warnings
                .any { "Per-truck telemetry tick lag p95" in it },
        )
    }
}
