/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.messaging.RedisMessageRelay
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testAccessTokenSessionValidator
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryDispatchPlan
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.roundBuyerCoordinate
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.VehicleLocationBatchResponseDto
import com.mozgobolt.feature.vehicleTracking.routing.vehicleTrackingRoutes
import com.mozgobolt.loadtest.LatencyHistogram
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.url
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

private const val VIEWER_COUNT = 100
private const val NEARBY_VANS = 12L
private const val TRACKED_VAN = 1L
private const val WITHDRAWN_VAN = 2L
private const val WIDE_TIER_VAN = NEARBY_VANS + 1L
private const val INITIAL_SEQUENCE = 1L
private const val TIMED_BATCHES = 6L
private val HOTSPOT = GeoPoint(47.8351, 22.1283)
private val SCENARIO_DEADLINE = 25.seconds

/** Two independent hubs and SSE route instances share a real broker; Ktor clients run in the same JVM. */
class NearbyFanoutRealValkeyTest {
    @Test
    fun `100 nearby viewers converge across reconnects and a later sharing withdrawal`() =
        testApplication {
            skipIfNoDocker()
            configureTestEnvironment()
            GenericContainer(DockerImageName.parse("valkey/valkey:9.2.0-alpine")).withExposedPorts(6379).use { broker ->
                broker.start()
                val uri = "redis://${broker.host}:${broker.getMappedPort(6379)}"
                NearbyTestNode(uri).use { nodeA ->
                    NearbyTestNode(uri).use { nodeB ->
                        nodeA.start()
                        nodeB.start()
                        application {
                            installTestModules()
                            routing {
                                mountNode("node-a", nodeA)
                                mountNode("node-b", nodeB)
                            }
                        }
                        startApplication()

                        createClient { install(SSE) }.use { client ->
                            val scenario = NearbyFanoutScenario(client, nodeA, nodeB, sharedAliasCodec)
                            withTimeout(SCENARIO_DEADLINE) { scenario.run() }
                        }
                    }
                }
            }
        }

    private val sharedAliasCodec = LiveVehicleAliasCodec.fromParentKey("nearby-fanout-real-valkey-test")

    private fun Route.mountNode(
        name: String,
        node: NearbyTestNode,
    ) {
        route("/$name") {
            apiV1 {
                vehicleTrackingRoutes(
                    UnusedTelemetry,
                    node.hub,
                    testAccessTokenSessionValidator(),
                    FakeIdempotencyStore(),
                    isUserEmailVerified = { true },
                    liveVehicleAliasCodec = sharedAliasCodec,
                    sseLimiter = SseConnectionLimiter(maxPerIp = 500),
                )
            }
        }
    }

    private object UnusedTelemetry : VehicleTrackingService {
        override suspend fun prepareTelemetry(
            vendorUserId: Long,
            sessionFamilyId: String,
            points: List<TelemetryPoint>,
        ) = error("This scenario injects post-ingest fixes")

        override suspend fun publishTelemetry(plan: TelemetryDispatchPlan): Unit =
            error("This scenario injects post-ingest fixes")
    }
}

private class NearbyTestNode(
    uri: String,
) : AutoCloseable {
    private val relay = RedisMessageRelay(uri)
    private val scope = ApplicationBackgroundScope()
    val hub = RedisRelayVehicleLocationHub(InMemoryVehicleLocationHub(H3CellIndexer()), relay, scope)

    suspend fun start() {
        relay.start()
        hub.start()
        hub.awaitSubscriptionReady()
    }

    override fun close() {
        hub.stop()
        scope.cancel()
        relay.stop()
    }
}

private data class NearbyViewer(
    val node: String,
    val center: GeoPoint,
    val radiusKm: Double,
    val actorId: Long,
) {
    val expectedVehicleIds: Set<Long>
        get() = if (radiusKm == 5.0) (1L..NEARBY_VANS).toSet() else (1L..WIDE_TIER_VAN).toSet()
}

private data class NearbyView(
    val positions: Map<String, NearbyPin> = emptyMap(),
    val receivedAt: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow(),
)

private data class NearbyPin(
    val recordedAt: Instant,
    val longitude: Double,
)

private data class NearbyConnection(
    val job: Job,
    val snapshot: CompletableDeferred<NearbySnapshot>,
    val currentView: MutableStateFlow<NearbyView>,
)

private data class NearbySnapshot(
    val vehicleAliases: Set<String>,
    val latency: Duration,
)

private class NearbyFanoutScenario(
    private val client: HttpClient,
    private val nodeA: NearbyTestNode,
    private val nodeB: NearbyTestNode,
    private val aliasCodec: LiveVehicleAliasCodec,
) {
    private val indexer = H3CellIndexer()
    private val snapshot = LatencyHistogram()
    private val reconnect = LatencyHistogram()
    private val publish = LatencyHistogram()
    private val localDelivery = LatencyHistogram()
    private val relayDelivery = LatencyHistogram()

    suspend fun run(): Unit =
        coroutineScope {
            val initial = Instant.now()
            assertEquals(WIDE_TIER_VAN.toInt(), nodeA.hub.publishBatchIfCurrent(batch(INITIAL_SEQUENCE, initial)).size)
            while (nodeB.hub.lastKnownLocation(WIDE_TIER_VAN)?.recordedAt != initial) delay(2.milliseconds)
            val connections = viewers().associateWith { viewer -> connect(viewer) }.toMutableMap()

            try {
                awaitSnapshots(connections, snapshot)
                exerciseUpdates(connections)
                reconnectSecondNode(this, connections)
                verifyWithdrawal(connections)

                println("NEARBY_FANOUT snapshot=${snapshot.summary()} reconnect=${reconnect.summary()}")
                println(
                    "NEARBY_FANOUT publish=${publish.summary()} " +
                        "local=${localDelivery.summary()} relay=${relayDelivery.summary()}",
                )
            } finally {
                connections.values.forEach { it.job.cancelAndJoin() }
            }
        }

    private fun aliasFor(
        vehicleId: Long,
        asOf: Instant = Instant.now(),
    ): String = aliasCodec.encode(vehicleId = vehicleId, assignmentId = vehicleId, asOf = asOf)

    private fun viewers(): List<NearbyViewer> =
        (0 until VIEWER_COUNT).map { offset ->
            NearbyViewer(
                node = if (offset % 2 == 0) "node-a" else "node-b",
                center = GeoPoint(HOTSPOT.latitude + (offset - VIEWER_COUNT / 2) * 0.00001, HOTSPOT.longitude),
                radiusKm = if (offset % 4 >= 2) 15.0 else 5.0,
                actorId = 100L + offset,
            )
        }

    private fun CoroutineScope.connect(viewer: NearbyViewer): NearbyConnection {
        val snapshot = CompletableDeferred<NearbySnapshot>()
        val currentView = MutableStateFlow(NearbyView())
        val accessToken = testAccessTokenFor(userId = viewer.actorId, role = "BUYER")
        val job =
            launch {
                val start = TimeSource.Monotonic.markNow()
                client.sse(
                    request = {
                        url("http://localhost/${viewer.node}/api/v1/vehicle-tracking/live")
                        url.parameters.append("lat", viewer.center.latitude.toString())
                        url.parameters.append("lon", viewer.center.longitude.toString())
                        url.parameters.append("radiusKm", viewer.radiusKm.toString())
                        bearerAuth(accessToken)
                    },
                ) {
                    incoming.collect { event ->
                        when (event.event) {
                            "snapshot", "updates" -> {
                                val receivedAt = TimeSource.Monotonic.markNow()
                                val batch =
                                    Json.decodeFromString<VehicleLocationBatchResponseDto>(
                                        requireNotNull(event.data),
                                    )
                                val previous =
                                    if (event.event ==
                                        "snapshot"
                                    ) {
                                        emptyMap()
                                    } else {
                                        currentView.value.positions
                                    }
                                currentView.value =
                                    NearbyView(
                                        (previous - batch.offlineVehicleAliases.toSet()) +
                                            batch.positions.associate {
                                                it.vehicleAlias to
                                                    NearbyPin(Instant.parse(it.recordedAt), it.longitude)
                                            },
                                        receivedAt,
                                    )
                                if (event.event == "snapshot") {
                                    val area = requireNotNull(batch.area)
                                    assertEquals(viewer.center, GeoPoint(area.latitude, area.longitude))
                                    assertEquals(viewer.radiusKm, area.radiusKm)
                                    snapshot.complete(
                                        NearbySnapshot(
                                            currentView.value.positions.keys,
                                            receivedAt - start,
                                        ),
                                    )
                                }
                            }

                            "reconnect" -> {
                                error("The controlled live-map workload did not converge")
                            }
                        }
                    }
                }
            }
        return NearbyConnection(job, snapshot, currentView)
    }

    private suspend fun awaitSnapshots(
        connections: Map<NearbyViewer, NearbyConnection>,
        histogram: LatencyHistogram,
    ) {
        val asOf = Instant.now()
        connections.forEach { (viewer, connection) ->
            val initial = connection.snapshot.await()
            assertEquals(viewer.expectedVehicleIds.map { aliasFor(it, asOf) }.toSet(), initial.vehicleAliases)
            histogram.record(initial.latency)
        }
    }

    private suspend fun exerciseUpdates(connections: Map<NearbyViewer, NearbyConnection>) {
        for (sequence in (INITIAL_SEQUENCE + 1)..(INITIAL_SEQUENCE + TIMED_BATCHES)) {
            val recordedAt = Instant.now()
            val points = batch(sequence, recordedAt)
            val sent = TimeSource.Monotonic.markNow()
            val publication = measureTimedValue { nodeA.hub.publishBatchIfCurrent(points) }
            assertEquals(points.size, publication.value.size)
            publish.record(publication.duration)
            val trackedAlias = aliasFor(TRACKED_VAN, recordedAt)
            val expectedLon = roundBuyerCoordinate(trackedLongitude(sequence))
            connections.forEach { (viewer, connection) ->
                val view =
                    connection.currentView.first {
                        it.positions[trackedAlias]?.longitude == expectedLon
                    }
                assertEquals(expectedLon, view.positions.getValue(trackedAlias).longitude, 0.0005)
                val histogram = if (viewer.node == "node-a") localDelivery else relayDelivery
                histogram.record(view.receivedAt - sent)
            }
        }
    }

    private suspend fun reconnectSecondNode(
        scope: CoroutineScope,
        connections: MutableMap<NearbyViewer, NearbyConnection>,
    ) {
        val previous = connections.filterKeys { it.node == "node-b" }
        previous.values.forEach { it.job.cancelAndJoin() }
        val replacements = previous.keys.associateWith { viewer -> scope.connect(viewer) }
        connections.putAll(replacements)
        val nextSequence = INITIAL_SEQUENCE + TIMED_BATCHES + 1
        val recordedAt = Instant.now()
        val points = batch(nextSequence, recordedAt)
        assertEquals(points.size, nodeA.hub.publishBatchIfCurrent(points).size)
        awaitSnapshots(replacements, reconnect)
        val trackedAlias = aliasFor(TRACKED_VAN, recordedAt)
        val expectedLon = roundBuyerCoordinate(trackedLongitude(nextSequence))
        connections.values.forEach { connection ->
            val view = connection.currentView.first { it.positions[trackedAlias]?.longitude == expectedLon }
            assertEquals(expectedLon, view.positions.getValue(trackedAlias).longitude, 0.0005)
        }
    }

    private suspend fun verifyWithdrawal(connections: Map<NearbyViewer, NearbyConnection>) {
        val nextSequence = INITIAL_SEQUENCE + TIMED_BATCHES + 2
        val recordedAt = Instant.now()
        val points = batch(nextSequence, recordedAt)
        assertTrue(nodeA.hub.markOffline(vehicleId = WITHDRAWN_VAN, assignmentId = WITHDRAWN_VAN))
        val accepted = nodeA.hub.publishBatchIfCurrent(points)
        assertEquals(points.filterNot { it.vehicleId == WITHDRAWN_VAN }, accepted)
        val trackedAlias = aliasFor(TRACKED_VAN, recordedAt)
        val withdrawnAlias = aliasFor(WITHDRAWN_VAN, recordedAt)
        val expectedLon = roundBuyerCoordinate(trackedLongitude(nextSequence))
        connections.forEach { (viewer, connection) ->
            val view =
                connection.currentView.first {
                    it.positions[trackedAlias]?.longitude == expectedLon && withdrawnAlias !in it.positions
                }
            assertEquals(expectedLon, view.positions.getValue(trackedAlias).longitude, 0.0005)
            assertEquals(
                (viewer.expectedVehicleIds - WITHDRAWN_VAN).map { aliasFor(it, recordedAt) }.toSet(),
                view.positions.keys,
            )
        }
    }

    private fun batch(
        sequence: Long,
        recordedAt: Instant,
    ): List<VehicleLocationUpdate> =
        (1L..WIDE_TIER_VAN).map { vehicleId ->
            val longitude =
                when (vehicleId) {
                    WIDE_TIER_VAN -> HOTSPOT.longitude + 0.1
                    TRACKED_VAN -> trackedLongitude(sequence)
                    else -> HOTSPOT.longitude + vehicleId * 0.0001
                }
            VehicleLocationUpdate(
                vehicleId = vehicleId,
                vendorUserId = vehicleId,
                latitude = HOTSPOT.latitude,
                longitude = longitude,
                recordedAt = recordedAt,
                cellId = indexer.cellFor(HOTSPOT.latitude, longitude),
                sharesLocationWithCustomers = true,
                assignmentId = vehicleId,
                locationSequence = sequence,
            )
        }

    private fun trackedLongitude(sequence: Long): Double = HOTSPOT.longitude + sequence * 0.001
}
