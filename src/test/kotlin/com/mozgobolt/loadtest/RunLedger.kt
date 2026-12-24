/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.loadtest

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import java.time.Instant
import kotlin.math.round

// A map is checked a few seconds after connecting while trucks keep moving: the check tolerates a
// vehicle sitting this close to the radius edge, since it may have crossed it since the snapshot.
private const val SETTLED_MARGIN_KM = 0.2

private const val SCHEDULER_LAG_WARNING_MS = 50.0
private const val MILLIS_PER_SECOND = 1_000.0
private const val DELIVERY_RATIO_WARNING = 0.99
private const val NO_MARGIN_KM = 0.0
private const val PIN_ROUNDING_MARGIN_KM = 0.08 // Three decimal places can shift a public pin by up to ~80 m.
private const val PUBLIC_PIN_SCALE = 1_000.0
private const val TIMESTAMP_BUCKET_SECONDS = 30L

private fun TelemetryPoint.publicPin() =
    GeoPoint(
        round(latitude * PUBLIC_PIN_SCALE) / PUBLIC_PIN_SCALE,
        round(longitude * PUBLIC_PIN_SCALE) / PUBLIC_PIN_SCALE,
    )

private fun GeoPoint.roundedPublicPin() =
    GeoPoint(
        round(latitude * PUBLIC_PIN_SCALE) / PUBLIC_PIN_SCALE,
        round(longitude * PUBLIC_PIN_SCALE) / PUBLIC_PIN_SCALE,
    )

private fun Instant.bucketedTimestamp(): Instant =
    Instant.ofEpochSecond(Math.floorDiv(epochSecond, TIMESTAMP_BUCKET_SECONDS) * TIMESTAMP_BUCKET_SECONDS)

private data class PointKey(
    val position: GeoPoint,
    val recordedAtBucket: Instant,
)

private data class AcceptedVehiclePosition(
    val vehicleId: Long,
    val position: GeoPoint,
    val recordedAt: Instant,
)

private data class SessionLog(
    val nodeName: String,
    val center: GeoPoint,
    val radiusKm: Double,
    val connected: Boolean = false,
    val liveFrom: MonotonicMark? = null,
    val lastEventByAlias: MutableMap<String, LiveFeedEvent> = HashMap(),
)

private val LiveFeedEvent.failureReason: String?
    get() =
        when (this) {
            is LiveFeedEvent.Rejected -> "live connection rejected (non-200)"

            is LiveFeedEvent.ServerError -> "server sent an error event on the live stream"

            is LiveFeedEvent.Malformed -> "live stream frame could not be decoded: $reason"

            is LiveFeedEvent.Closed -> "live stream ended without the client closing it"

            is LiveFeedEvent.Connected,
            is LiveFeedEvent.Snapshot,
            is LiveFeedEvent.Location,
            is LiveFeedEvent.Offline,
            LiveFeedEvent.Reconnect,
            -> null
        }

private val LiveFeedEvent.name: String
    get() =
        when (this) {
            is LiveFeedEvent.Connected -> "connected"
            is LiveFeedEvent.Snapshot -> "snapshot"
            is LiveFeedEvent.Location -> "location"
            is LiveFeedEvent.Offline -> "offline"
            LiveFeedEvent.Reconnect -> "reconnect"
            is LiveFeedEvent.ServerError -> "error"
            is LiveFeedEvent.Rejected -> "rejected"
            is LiveFeedEvent.Malformed -> "malformed"
            is LiveFeedEvent.Closed -> "closed"
        }

/**
 * Folds [Observation]s into the numbers and verdicts of one run. It is deliberately mutable and
 * deliberately single-threaded: exactly one collector coroutine calls [record], so it needs no
 * synchronisation, and [report] is called only after that collector has finished.
 */
internal class RunLedger {
    private val requestLatency = mutableMapOf<String, LatencyHistogram>()
    private val statusCounts = sortedMapOf<String, Int>()
    private val eventCounts = sortedMapOf<String, Int>()
    private val generatorLag = mutableMapOf<LagSource, LatencyHistogram>()
    private val failures = linkedMapOf<String, Int>()
    private val deliveryLatency = LatencyHistogram()
    private val telemetryPostsByNode = sortedMapOf<String, Int>()

    private val sentAt = HashMap<PointKey, MonotonicMark>()
    private val inFlightBatches = HashMap<Long, List<TelemetryPoint>>()
    private val lastAcceptedByVehicle = HashMap<Long, AcceptedVehiclePosition>()
    private val sessions = HashMap<Int, SessionLog>()
    private val connectedConnectionsByNode = sortedMapOf<String, Int>()
    private val concurrentConnectionsByNode = HashMap<String, Int>()
    private val peakConcurrentConnectionsByNode = sortedMapOf<String, Int>()

    private var sessionsOpened = 0
    private var concurrentConnections = 0
    private var peakConcurrentConnections = 0
    private var expectedDeliveries = 0L
    private var observedDeliveries = 0L
    private var outsideRadiusEvents = 0

    fun record(observation: Observation) {
        when (observation) {
            is Observation.RequestCompleted -> {
                recordRequest(observation)
            }

            is Observation.TelemetrySent -> {
                recordTelemetrySent(observation)
            }

            is Observation.TelemetryAcknowledged -> {
                recordTelemetryAcknowledged(observation)
            }

            is Observation.ViewerConnecting -> {
                recordViewerConnecting(observation)
            }

            is Observation.ViewerEventReceived -> {
                recordViewerEvent(observation)
            }

            is Observation.ViewerLeft -> {
                recordViewerLeft(observation.sessionId)
            }

            is Observation.MapChecked -> {
                recordMapCheck(observation)
            }

            is Observation.GeneratorLag -> {
                generatorLag.getOrPut(observation.source, ::LatencyHistogram).record(observation.lag)
            }

            is Observation.FunctionalFailure -> {
                fail(observation.message)
            }
        }
    }

    fun report(description: RunDescription): LoadTestReport {
        val deliveryRatio = if (expectedDeliveries == 0L) 1.0 else observedDeliveries.toDouble() / expectedDeliveries
        return LoadTestReport(
            run = description,
            requests = requestLatency.mapValues { it.value.summary() }.toSortedMap(),
            httpStatuses = statusCounts,
            telemetryPostsByNode = telemetryPostsByNode,
            liveFeed =
                LiveFeedSummary(
                    events = eventCounts,
                    sessionsOpened = sessionsOpened,
                    peakConcurrentConnections = peakConcurrentConnections,
                    connectedConnectionsByNode = connectedConnectionsByNode,
                    peakConcurrentConnectionsByNode = peakConcurrentConnectionsByNode,
                    outsideRadiusEvents = outsideRadiusEvents,
                    expectedLiveDeliveries = expectedDeliveries,
                    observedLiveDeliveries = observedDeliveries,
                    liveDeliveryRatio = deliveryRatio,
                    deliveryLatency = deliveryLatency.summary(),
                ),
            generator = generatorLag.mapKeys { it.key.name }.mapValues { it.value.summary() }.toSortedMap(),
            warnings = warnings(description, deliveryRatio),
            functionalFailures = failures,
        )
    }

    fun requirePeakConcurrentConnections(expectedByNode: Map<String, Int>) {
        expectedByNode.forEach { (nodeName, expected) ->
            val peak = peakConcurrentConnectionsByNode[nodeName] ?: 0
            if (peak < expected) {
                fail(
                    "only $peak of $expected requested live connections were open concurrently on $nodeName",
                )
            }
        }
    }

    fun verifyAllTelemetryAcknowledged() {
        if (inFlightBatches.isNotEmpty()) {
            fail("${inFlightBatches.size} telemetry batch(es) were sent but never acknowledged")
        }
    }

    fun requireTelemetryPostsByNode(expectedNodes: Collection<String>) {
        expectedNodes.forEach { nodeName ->
            if ((telemetryPostsByNode[nodeName] ?: 0) == 0) {
                fail("no telemetry posts were sent through $nodeName")
            }
        }
    }

    private fun recordRequest(observation: Observation.RequestCompleted) {
        requestLatency.getOrPut(observation.name, ::LatencyHistogram).record(observation.latency)
        statusCounts.merge("${observation.name}:${observation.status}", 1, Int::plus)
        if (observation.name == LiveApi.TELEMETRY_POST) {
            telemetryPostsByNode.merge(observation.nodeName, 1, Int::plus)
        }
    }

    private fun recordTelemetrySent(observation: Observation.TelemetrySent) {
        val finalPoint = observation.points.last()
        val finalPosition = finalPoint.publicPin()
        sentAt[PointKey(finalPosition, finalPoint.recordedAt.bucketedTimestamp())] = observation.sentAt
        inFlightBatches[observation.vehicleId] = observation.points
        for (session in sessions.values) {
            if (!session.isLiveAt(observation.sentAt)) continue
            if (session.center.distanceKmTo(finalPosition) <= session.radiusKm) {
                expectedDeliveries++
            }
        }
    }

    private fun recordTelemetryAcknowledged(observation: Observation.TelemetryAcknowledged) {
        val batch = inFlightBatches.remove(observation.vehicleId)
        if (observation.status == HTTP_ACCEPTED && batch != null) {
            val point = batch.last()
            lastAcceptedByVehicle[observation.vehicleId] =
                AcceptedVehiclePosition(
                    observation.vehicleId,
                    point.publicPin(),
                    point.recordedAt,
                )
        } else {
            fail("telemetry batch was not accepted with HTTP 202")
        }
    }

    private fun recordViewerConnecting(observation: Observation.ViewerConnecting) {
        sessionsOpened++
        sessions[observation.sessionId] =
            SessionLog(
                nodeName = observation.nodeName,
                center = observation.center,
                radiusKm = observation.radiusKm,
            )
    }

    private fun recordViewerLeft(sessionId: Int) {
        val session = sessions.remove(sessionId) ?: return
        if (session.connected) {
            concurrentConnections--
            val nodeConnections = concurrentConnectionsByNode.getValue(session.nodeName) - 1
            if (nodeConnections == 0) {
                concurrentConnectionsByNode.remove(session.nodeName)
            } else {
                concurrentConnectionsByNode[session.nodeName] = nodeConnections
            }
        }
    }

    private fun recordViewerEvent(observation: Observation.ViewerEventReceived) {
        val session = sessions[observation.sessionId] ?: return
        if (session.nodeName != observation.nodeName) {
            fail("live event for session ${observation.sessionId} came from unexpected node ${observation.nodeName}")
            return
        }
        val event = observation.event
        eventCounts.merge(event.name, 1, Int::plus)
        event.failureReason?.let(::fail)

        if (event is LiveFeedEvent.Connected) {
            recordConnected(session, observation, event)
        }
        if (event is LiveFeedEvent.Snapshot) {
            recordSnapshot(session, observation, event)
        }
        if (event is LiveFeedEvent.Rejected) statusCounts.merge("$SSE_CONNECT:${event.status}", 1, Int::plus)
        recordSessionEvent(session, event, observation.at)
    }

    private fun recordConnected(
        session: SessionLog,
        observation: Observation.ViewerEventReceived,
        event: LiveFeedEvent.Connected,
    ) {
        if (!session.connected) {
            concurrentConnections++
            connectedConnectionsByNode.merge(session.nodeName, 1, Int::plus)
            val nodeConnections = (concurrentConnectionsByNode[session.nodeName] ?: 0) + 1
            concurrentConnectionsByNode[session.nodeName] = nodeConnections
            peakConcurrentConnectionsByNode[session.nodeName] =
                maxOf(peakConcurrentConnectionsByNode[session.nodeName] ?: 0, nodeConnections)
            peakConcurrentConnections = maxOf(peakConcurrentConnections, concurrentConnections)
        }
        sessions[observation.sessionId] = session.copy(connected = true)
        requestLatency.getOrPut(SSE_CONNECT, ::LatencyHistogram).record(event.latency)
        statusCounts.merge("$SSE_CONNECT:$HTTP_OK", 1, Int::plus)
    }

    private fun recordSnapshot(
        session: SessionLog,
        observation: Observation.ViewerEventReceived,
        snapshot: LiveFeedEvent.Snapshot,
    ) {
        val expectedTier = DISCOVERY_TIERS_KM.firstOrNull { it >= session.radiusKm }
        if (snapshot.center != session.center || snapshot.radiusKm != expectedTier) {
            fail("snapshot area differs from the requested center or effective radius tier")
            return
        }
        requestLatency.getOrPut(SSE_SNAPSHOT, ::LatencyHistogram).record(snapshot.latency)
        session.lastEventByAlias.clear()
        sessions[observation.sessionId] = session.copy(radiusKm = snapshot.radiusKm, liveFrom = observation.at)
    }

    private fun recordSessionEvent(
        session: SessionLog,
        event: LiveFeedEvent,
        receivedAt: MonotonicMark,
    ) {
        when (event) {
            is LiveFeedEvent.Location -> {
                session.lastEventByAlias[event.fix.vehicleAlias] = event
                recordLocation(session, event.fix, receivedAt)
            }

            is LiveFeedEvent.Offline -> {
                session.lastEventByAlias[event.vehicleAlias] = event
            }

            is LiveFeedEvent.Connected,
            is LiveFeedEvent.Snapshot,
            LiveFeedEvent.Reconnect,
            is LiveFeedEvent.ServerError,
            is LiveFeedEvent.Rejected,
            is LiveFeedEvent.Malformed,
            is LiveFeedEvent.Closed,
            -> {}
        }
    }

    private fun recordLocation(
        session: SessionLog,
        fix: VehicleFix,
        receivedAt: MonotonicMark,
    ) {
        if (session.center.distanceKmTo(fix.position) > session.radiusKm + PIN_ROUNDING_MARGIN_KM) {
            outsideRadiusEvents++
            fail("live event outside the requested radius")
        }
        val sentTime = sentAt[PointKey(fix.position.roundedPublicPin(), fix.recordedAt.bucketedTimestamp())]
        if (sentTime != null && session.isLiveAt(sentTime)) {
            observedDeliveries++
            deliveryLatency.record(receivedAt - sentTime)
        }
    }

    private fun recordMapCheck(observation: Observation.MapChecked) {
        val session = sessions[observation.sessionId] ?: return
        if (session.liveFrom == null) {
            if (observation.phase == CheckPhase.FINAL) {
                fail("final map check: the stream never delivered a valid snapshot")
            }
            return
        }
        val margin = if (observation.phase == CheckPhase.SETTLED) SETTLED_MARGIN_KM else NO_MARGIN_KM

        val shownPins = observation.map.vehicles.values
        val requiredRadiusKm = session.radiusKm - margin
        val allowedRadiusKm = session.radiusKm + margin
        val missing =
            lastAcceptedByVehicle.values
                .filter { expected ->
                    session.center.distanceKmTo(expected.position) <= requiredRadiusKm &&
                        shownPins.none { it.position.distanceKmTo(expected.position) <= PIN_ROUNDING_MARGIN_KM }
                }.map(AcceptedVehiclePosition::vehicleId)
                .sorted()
        val mayShow =
            lastAcceptedByVehicle.values
                .filter { session.center.distanceKmTo(it.position) <= allowedRadiusKm }
                .mapTo(HashSet(), AcceptedVehiclePosition::vehicleId)
        val unexpected =
            shownPins
                .filter { pin ->
                    session.center.distanceKmTo(pin.position) > allowedRadiusKm + PIN_ROUNDING_MARGIN_KM ||
                        lastAcceptedByVehicle.isEmpty()
                }.map(VehicleFix::vehicleAlias)
                .sorted()

        reportMapCheckViolations(observation, session, missing, unexpected)
        if (observation.phase == CheckPhase.FINAL) {
            checkFinalPinPositions(observation.map, mayShow, unexpected.toSet())
        }
    }

    private fun reportMapCheckViolations(
        observation: Observation.MapChecked,
        session: SessionLog,
        missing: List<Long>,
        unexpected: List<String>,
    ) {
        val context =
            "session=${observation.sessionId}, center=${session.center}, radiusKm=${session.radiusKm}"

        if (missing.isNotEmpty()) {
            fail(
                "${observation.phase} map check: an in-radius vehicle is missing ($context, " +
                    "vehicleDistances=${missingDetails(missing, session).take(10)})",
            )
        }
        if (unexpected.isNotEmpty()) {
            fail(
                "${observation.phase} map check: an out-of-radius vehicle is shown ($context, " +
                    "vehicleDistances=${unexpectedDetails(unexpected, observation, session).take(10)})",
            )
        }
    }

    private fun checkFinalPinPositions(
        map: LiveMapState,
        expectedVisible: Set<Long>,
        unexpectedAliases: Set<String>,
    ) {
        val expectedPositions =
            lastAcceptedByVehicle.values
                .filter { it.vehicleId in expectedVisible }
                .map(AcceptedVehiclePosition::position)
        val hasStalePin =
            expectedPositions.isNotEmpty() &&
                map.vehicles.values
                    .filterNot { it.vehicleAlias in unexpectedAliases }
                    .any { pin ->
                        expectedPositions.none { expected ->
                            expected.distanceKmTo(pin.position) <= PIN_ROUNDING_MARGIN_KM
                        }
                    }
        if (hasStalePin) fail("final map check: a visible van is not at its latest accepted position")
    }

    private fun missingDetails(
        missing: List<Long>,
        session: SessionLog,
    ): List<String> =
        missing.map { vehicleId ->
            val expected = lastAcceptedByVehicle.getValue(vehicleId)
            "$vehicleId(expected=${expected.position}@${expected.recordedAt}, " +
                "distance=${session.center.distanceKmTo(expected.position)}km)"
        }

    private fun unexpectedDetails(
        unexpected: List<String>,
        observation: Observation.MapChecked,
        session: SessionLog,
    ): List<String> =
        unexpected.map { vehicleAlias ->
            val shownVehicle = observation.map.vehicles.getValue(vehicleAlias)
            val shownPosition = shownVehicle.position
            val shownDistance = session.center.distanceKmTo(shownPosition)
            val expectedDetails =
                if (lastAcceptedByVehicle.isEmpty()) "no accepted telemetry in this run" else "out of radius"
            "$vehicleAlias(shown=$shownPosition, shownDistance=${shownDistance}km, " +
                "expected=$expectedDetails, lastEvent=${session.lastEventByAlias[vehicleAlias] ?: "none"})"
        }

    private fun SessionLog.isLiveAt(mark: MonotonicMark): Boolean = liveFrom?.let { mark >= it } == true

    private fun fail(message: String) {
        failures.merge(message, 1, Int::plus)
    }

    private fun warnings(
        description: RunDescription,
        deliveryRatio: Double,
    ): List<String> =
        buildList {
            val schedulerLagP99 = generatorLag[LagSource.SCHEDULER]?.summary()?.p99Ms ?: 0.0
            if (schedulerLagP99 > SCHEDULER_LAG_WARNING_MS) {
                add(
                    "Load generator scheduler lag p99 is ${schedulerLagP99}ms: the generator itself is saturated, " +
                        "so latencies are inflated. Run it on a separate machine or reduce the load.",
                )
            }
            val truckTickLagP95 = generatorLag[LagSource.TRUCK_TICK]?.summary()?.p95Ms ?: 0.0
            val requestIntervalMillis =
                description.truckIntervalSeconds * MILLIS_PER_SECOND / description.batchesPerInterval
            if (truckTickLagP95 > requestIntervalMillis) {
                add(
                    "Per-truck telemetry tick lag p95 is ${truckTickLagP95}ms, exceeding the configured " +
                        "${requestIntervalMillis}ms request interval; a truck cannot start its next upload " +
                        "until its previous one completes, so this run did not sustain the requested cadence.",
                )
            }
            if (deliveryRatio < DELIVERY_RATIO_WARNING) {
                add(
                    "Only ${"%.2f".format(deliveryRatio * PERCENT)}% of expected in-radius batch positions " +
                        "were observed; intermediate updates may be coalesced under backpressure. Use final-map " +
                        "convergence and reconnect counts to assess correctness.",
                )
            }
        }

    companion object {
        const val SSE_CONNECT = "sse.connect"
        const val SSE_SNAPSHOT = "sse.snapshot"
        private val DISCOVERY_TIERS_KM = doubleArrayOf(5.0, 10.0, 15.0)
        const val HTTP_OK = 200
        const val HTTP_ACCEPTED = 202
        private const val PERCENT = 100
    }
}
