/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.data.messaging.FakeMessageRelay
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val TEST_AWAIT_TIMEOUT = 2.seconds

// Deliberately short: this only bounds how long a negative assertion ("this never arrives") waits
// before concluding absence — unlike TEST_AWAIT_TIMEOUT, which bounds a positive assertion that
// would otherwise hang forever on a real regression. A short negative-check budget just keeps that
// one test from needlessly taking multiple seconds every run.
private val NEGATIVE_CHECK_BUDGET = 200.milliseconds
private const val TEST_LATITUDE = 47.4979
private const val TEST_LONGITUDE = 19.0402
private const val LEGACY_BATCH_SERIAL_NAME =
    "com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRelayMessage.Batch"
private const val LEGACY_OFFLINE_SERIAL_NAME =
    "com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRelayMessage.Offline"

private class BlockingMessageRelay : MessageRelay {
    data class Published(
        val channel: String,
        val message: String,
    )

    val firstPublishStarted = CompletableDeferred<Unit>()
    val releaseFirstPublish = CompletableDeferred<Unit>()
    val published = CopyOnWriteArrayList<Published>()

    override fun start() = Unit

    override fun stop() = Unit

    override suspend fun publish(
        channel: String,
        message: String,
    ) {
        if (firstPublishStarted.complete(Unit)) releaseFirstPublish.await()
        published += Published(channel, message)
    }

    override fun subscribe(channel: String): Flow<String> = emptyFlow()
}

class RedisRelayVehicleLocationHubTest {
    private val cellIndexer = H3CellIndexer()
    private val backgroundScopes = mutableListOf<ApplicationBackgroundScope>()

    private fun relayHub(relay: FakeMessageRelay): RedisRelayVehicleLocationHub {
        val backgroundScope = ApplicationBackgroundScope()
        backgroundScopes += backgroundScope
        return RedisRelayVehicleLocationHub(
            delegate = InMemoryVehicleLocationHub(cellIndexer),
            relay = relay,
            backgroundScope = backgroundScope,
        )
    }

    @AfterTest
    fun cancelBackgroundScopes() {
        backgroundScopes.forEach { it.cancel() }
        backgroundScopes.clear()
    }

    private fun update(vehicleId: Long) =
        VehicleLocationUpdate(
            vehicleId = vehicleId,
            vendorUserId = vehicleId,
            latitude = TEST_LATITUDE,
            longitude = TEST_LONGITUDE,
            recordedAt = Instant.now(),
            cellId = cellIndexer.cellFor(TEST_LATITUDE, TEST_LONGITUDE),
        )

    @Test
    fun `publish updates this instance's own local hub immediately`() {
        val hub = relayHub(FakeMessageRelay())

        hub.publish(update(vehicleId = 1))

        assertEquals(1L, hub.lastKnownLocation(vehicleId = 1)?.vehicleId)
    }

    @Test
    fun `publish relays the update to the shared channel`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hub = relayHub(relay)

            hub.publish(update(vehicleId = 7))

            // publish() relays on a background coroutine launched from hub's own scope — poll
            // briefly rather than assuming it's already landed by the time publish() returns.
            withTimeout(TEST_AWAIT_TIMEOUT) {
                while (relay.published.none { it.channel == VEHICLE_LOCATION_CHANNEL_V2 }) delay(10)
            }
            assertEquals(
                setOf(VEHICLE_LOCATION_CHANNEL_V2),
                relay.published.map { it.channel }.toSet(),
            )
            assertEquals(1, relay.published.size)
            val v2Payload = relay.published.single().message
            assertEquals(
                "Batch",
                Json
                    .parseToJsonElement(v2Payload)
                    .jsonObject["type"]
                    ?.jsonPrimitive
                    ?.content,
            )
        }

    @Test
    fun `batch publish relays the final per-vehicle position while returning every accepted point`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubA = relayHub(relay)
            val hubB = relayHub(relay)
            val first = update(vehicleId = 42).copy(sharesLocationWithCustomers = true)
            val otherVehicle = update(vehicleId = 43).copy(sharesLocationWithCustomers = true, locationSequence = 1)
            val updates =
                listOf(first.copy(locationSequence = 1), otherVehicle) +
                    (2L..100L).map { sequence ->
                        first.copy(
                            recordedAt = first.recordedAt.plusMillis(sequence),
                            idempotencyKey = UUID.randomUUID(),
                            locationSequence = sequence,
                        )
                    }

            hubB.start()
            try {
                awaitLocationSubscriptions(relay)

                assertEquals(updates, hubA.publishBatchIfCurrent(updates))
                awaitRelayCount(relay, expectedCount = 1)
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (hubB.lastKnownLocation(vehicleId = 42)?.locationSequence !=
                        updates.last().locationSequence
                    ) {
                        delay(10)
                    }
                }
                assertEquals(1, relay.published.size)
                val publishedPositions =
                    relay.published.map { published ->
                        Json
                            .parseToJsonElement(published.message)
                            .jsonObject["positions"]!!
                            .jsonArray
                    }
                assertEquals(listOf(2), publishedPositions.map { it.size })
                val expectedIdempotencyKeys =
                    listOf(otherVehicle.idempotencyKey.toString(), updates.last().idempotencyKey.toString())
                val relayedIdempotencyKeys =
                    publishedPositions.single().map { position ->
                        position.jsonObject["idempotencyKey"]?.jsonPrimitive?.content
                    }
                assertEquals(expectedIdempotencyKeys, relayedIdempotencyKeys)
                assertEquals(updates.last(), hubB.lastKnownLocation(vehicleId = 42))
                assertEquals(otherVehicle, hubB.lastKnownLocation(vehicleId = 43))
            } finally {
                hubB.stop()
            }
        }

    @Test
    fun `relay publisher bounds queued work and counts the newest dropped message`() =
        runBlocking {
            val relay = BlockingMessageRelay()
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerVehicleTrackingMetrics(registry)
            val backgroundScope = ApplicationBackgroundScope()
            backgroundScopes += backgroundScope
            val hub =
                RedisRelayVehicleLocationHub(
                    delegate = InMemoryVehicleLocationHub(cellIndexer),
                    relay = relay,
                    backgroundScope = backgroundScope,
                    metrics = metrics,
                )
            val queuedUpdates =
                (2L..(RELAY_PUBLISH_QUEUE_CAPACITY + 1).toLong()).map { vehicleId ->
                    update(vehicleId)
                }

            try {
                relay.start()
                assertTrue(hub.publishIfCurrent(update(vehicleId = 1)))
                withTimeout(TEST_AWAIT_TIMEOUT) { relay.firstPublishStarted.await() }

                queuedUpdates.forEach { assertTrue(hub.publishIfCurrent(it)) }
                val overflowedUpdate = update(vehicleId = (RELAY_PUBLISH_QUEUE_CAPACITY + 2).toLong())
                assertTrue(hub.publishIfCurrent(overflowedUpdate))
                assertEquals(overflowedUpdate, hub.lastKnownLocation(overflowedUpdate.vehicleId))
                assertEquals(
                    1.0,
                    registry
                        .get("mozgobolt.vehicle_tracking.live_map.relay.publish.dropped")
                        .counter()
                        .count(),
                )

                relay.releaseFirstPublish.complete(Unit)
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (
                        relay.published
                            .filter { it.channel == VEHICLE_LOCATION_CHANNEL_V2 }
                            .sumOf { publication ->
                                Json
                                    .parseToJsonElement(publication.message)
                                    .jsonObject["positions"]!!
                                    .jsonArray
                                    .size
                            } < RELAY_PUBLISH_QUEUE_CAPACITY + 1
                    ) {
                        delay(10)
                    }
                }
                val relayedVehicleIds =
                    relay.published
                        .filter { it.channel == VEHICLE_LOCATION_CHANNEL_V2 }
                        .flatMap { publication ->
                            Json
                                .parseToJsonElement(publication.message)
                                .jsonObject["positions"]!!
                                .jsonArray
                                .map { position ->
                                    position.jsonObject["vehicleId"]!!
                                        .jsonPrimitive.content
                                        .toLong()
                                }
                        }
                assertEquals((1L..(RELAY_PUBLISH_QUEUE_CAPACITY + 1).toLong()).toList(), relayedVehicleIds)
            } finally {
                relay.releaseFirstPublish.complete(Unit)
                backgroundScope.cancelAndJoin()
                registry.close()
            }
        }

    @Test
    fun `relay publisher absorbs a 300-vehicle burst of 200-point batches`() =
        runBlocking {
            val relay = BlockingMessageRelay()
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerVehicleTrackingMetrics(registry)
            val backgroundScope = ApplicationBackgroundScope()
            backgroundScopes += backgroundScope
            val hub =
                RedisRelayVehicleLocationHub(
                    delegate = InMemoryVehicleLocationHub(cellIndexer),
                    relay = relay,
                    backgroundScope = backgroundScope,
                    metrics = metrics,
                )
            val batches =
                (1L..300L).map { vehicleId ->
                    val firstPoint = update(vehicleId)
                    (1L..200L).map { sequence ->
                        firstPoint.copy(
                            recordedAt = firstPoint.recordedAt.plusMillis(sequence),
                            idempotencyKey = UUID.randomUUID(),
                            locationSequence = sequence,
                        )
                    }
                }

            try {
                relay.start()
                assertEquals(batches.first(), hub.publishBatchIfCurrent(batches.first()))
                withTimeout(TEST_AWAIT_TIMEOUT) { relay.firstPublishStarted.await() }

                batches.drop(1).forEach { batch ->
                    assertEquals(batch, hub.publishBatchIfCurrent(batch))
                }
                assertEquals(
                    0.0,
                    registry
                        .get("mozgobolt.vehicle_tracking.live_map.relay.publish.dropped")
                        .counter()
                        .count(),
                )

                relay.releaseFirstPublish.complete(Unit)
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (
                        relay.published
                            .filter { it.channel == VEHICLE_LOCATION_CHANNEL_V2 }
                            .sumOf { publication ->
                                Json
                                    .parseToJsonElement(publication.message)
                                    .jsonObject["positions"]!!
                                    .jsonArray
                                    .size
                            } < batches.size
                    ) {
                        delay(10)
                    }
                }
                val relayedPositions =
                    relay.published
                        .filter { it.channel == VEHICLE_LOCATION_CHANNEL_V2 }
                        .flatMap { publication ->
                            Json
                                .parseToJsonElement(publication.message)
                                .jsonObject["positions"]!!
                                .jsonArray
                        }

                assertEquals(300, relayedPositions.size)
                assertTrue(
                    relayedPositions.all { position ->
                        position
                            .jsonObject["locationSequence"]
                            ?.jsonPrimitive
                            ?.content
                            ?.toLong() == 200L
                    },
                )
            } finally {
                relay.releaseFirstPublish.complete(Unit)
                backgroundScope.cancelAndJoin()
                registry.close()
            }
        }

    // hubA's publish() relays to a real background dispatcher (Dispatchers.IO), and hubB's own
    // relay-consuming loop runs on another — a cross-thread hop, unlike this test suite's other
    // single-dispatcher hubs where a yield() is enough. lastKnownLocation() is a plain
    // ConcurrentHashMap read, safe to poll from the test's own coroutine while that hop completes.
    //
    // A plain poll loop bounded by a deadline, not a nested withTimeout: withTimeoutOrNull only
    // swallows a TimeoutCancellationException tied to its *own* job, so wrapping a second,
    // independently-timing-out withTimeout inside it doesn't work — that inner exception just
    // propagates straight through as an uncaught failure instead of yielding null.
    private suspend fun pollLastKnownLocation(
        hub: VehicleLocationHub,
        vehicleId: Long,
        budget: Duration = TEST_AWAIT_TIMEOUT,
    ): VehicleLocationUpdate? {
        val deadline = TimeSource.Monotonic.markNow() + budget
        while (true) {
            hub.lastKnownLocation(vehicleId)?.let { return it }
            if (deadline.hasPassedNow()) return null
            delay(10)
        }
    }

    @Test
    fun `a second instance sharing the same relay receives an update this instance published`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubA = relayHub(relay)
            val hubB = relayHub(relay)

            hubB.start()
            awaitLocationSubscriptions(relay)

            val update = update(vehicleId = 42).copy(locationSequence = 1)
            hubA.publish(update)

            awaitRelayCount(relay, expectedCount = 1)
            withTimeout(TEST_AWAIT_TIMEOUT) {
                while (hubB.lastKnownLocation(vehicleId = 42)?.locationSequence != update.locationSequence) delay(10)
            }
            assertEquals(update, hubB.lastKnownLocation(vehicleId = 42))
            assertEquals(1, relay.published.size)
            hubB.stop()
        }

    @Test
    fun `assignment-scoped offline relay rejects late old-session points on other instances`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubA = relayHub(relay)
            val hubB = relayHub(relay)
            val oldAssignment = update(vehicleId = 42).copy(assignmentId = 10)
            val newAssignment = update(vehicleId = 42).copy(assignmentId = 11)

            hubB.start()
            try {
                awaitLocationSubscriptions(relay)

                assertTrue(hubA.publishIfCurrent(oldAssignment))
                awaitRelayCount(relay, 1)
                awaitAssignment(hubB, vehicleId = 42, assignmentId = 10)

                assertTrue(hubA.markOffline(vehicleId = 42, assignmentId = 10))
                awaitRelayCount(relay, 2)
                assertTrue(relay.published.none { it.channel == VEHICLE_LOCATION_CHANNEL })
                awaitOffline(hubB, vehicleId = 42)
                assertNull(hubB.lastKnownLocation(vehicleId = 42))

                assertFalse(hubA.publishIfCurrent(oldAssignment.copy(recordedAt = Instant.now().plusSeconds(1))))
                assertEquals(2, relay.published.size, "an ended assignment must not relay another location")

                assertTrue(hubA.publishIfCurrent(newAssignment))
                awaitRelayCount(relay, 3)
                awaitAssignment(hubB, vehicleId = 42, assignmentId = 11)

                assertFalse(hubA.markOffline(vehicleId = 42, assignmentId = 10))
                assertEquals(3, relay.published.size, "an old offline signal must not be relayed")
                assertEquals(11L, hubB.lastKnownLocation(vehicleId = 42)?.assignmentId)
            } finally {
                hubB.stop()
            }
        }

    private suspend fun awaitRelayCount(
        relay: FakeMessageRelay,
        expectedCount: Int,
    ) {
        withTimeout(TEST_AWAIT_TIMEOUT) {
            while (relay.published.count { it.channel == VEHICLE_LOCATION_CHANNEL_V2 } < expectedCount) delay(10)
        }
    }

    private suspend fun awaitLocationSubscriptions(relay: FakeMessageRelay) {
        withTimeout(TEST_AWAIT_TIMEOUT) {
            relay.awaitSubscriber(VEHICLE_LOCATION_CHANNEL)
            relay.awaitSubscriber(VEHICLE_LOCATION_CHANNEL_V2)
        }
    }

    private suspend fun awaitAssignment(
        hub: VehicleLocationHub,
        vehicleId: Long,
        assignmentId: Long,
    ) {
        withTimeout(TEST_AWAIT_TIMEOUT) {
            while (hub.lastKnownLocation(vehicleId)?.assignmentId != assignmentId) delay(10)
        }
    }

    private suspend fun awaitOffline(
        hub: VehicleLocationHub,
        vehicleId: Long,
    ) {
        withTimeout(TEST_AWAIT_TIMEOUT) {
            while (hub.lastKnownLocation(vehicleId) != null) delay(10)
        }
    }

    @Test
    fun `a malformed message on the relay is skipped, not fatal to the collector loop`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubB = relayHub(relay)
            hubB.start()
            awaitLocationSubscriptions(relay)

            relay.publish(VEHICLE_LOCATION_CHANNEL, "not valid json")

            val hubA = relayHub(relay)
            hubA.publish(update(vehicleId = 5))

            assertEquals(5L, pollLastKnownLocation(hubB, vehicleId = 5)?.vehicleId)
            hubB.stop()
        }

    @Test
    fun `new instances decode legacy V1 batch and offline discriminator values`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hub = relayHub(relay)
            hub.start()
            try {
                awaitLocationSubscriptions(relay)
                val expected =
                    update(vehicleId = 42).copy(
                        assignmentId = 10,
                        sharesLocationWithCustomers = true,
                    )
                val assignmentId = checkNotNull(expected.assignmentId)
                val legacyBatch =
                    """
                    {"type":"$LEGACY_BATCH_SERIAL_NAME","positions":[{
                        "vehicleId":${expected.vehicleId},
                        "vendorUserId":${expected.vendorUserId},
                        "latitude":${expected.latitude},
                        "longitude":${expected.longitude},
                        "recordedAt":"${expected.recordedAt}",
                        "cellId":"${expected.cellId.value}",
                        "assignmentId":$assignmentId,
                        "sharesLocationWithCustomers":true,
                        "idempotencyKey":"${expected.idempotencyKey}"
                    }]}
                    """.trimIndent()

                relay.publish(VEHICLE_LOCATION_CHANNEL, legacyBatch)

                val actual = requireNotNull(pollLastKnownLocation(hub, vehicleId = expected.vehicleId))
                assertEquals(expected.copy(receivedAt = expected.recordedAt), actual)
                val legacyOffline =
                    """
                    {
                      "type":"$LEGACY_OFFLINE_SERIAL_NAME",
                      "vehicleId":${expected.vehicleId},
                      "assignmentId":$assignmentId
                    }
                    """.trimIndent()
                relay.publish(
                    VEHICLE_LOCATION_CHANNEL,
                    legacyOffline,
                )
                awaitOffline(hub, expected.vehicleId)
                assertNull(hub.lastKnownLocation(expected.vehicleId))
            } finally {
                hub.stop()
            }
        }

    @Test
    fun `stop cancels the relay-consuming loop, so a later relayed update never arrives`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubB = relayHub(relay)
            hubB.start()
            awaitLocationSubscriptions(relay)
            hubB.stop()

            val hubA = relayHub(relay)
            hubA.publish(update(vehicleId = 9))

            val arrivedAnyway = pollLastKnownLocation(hubB, vehicleId = 9, budget = NEGATIVE_CHECK_BUDGET)
            assertNull(arrivedAnyway)
        }

    @Test
    fun `terminal offline overwrites pending position and is never dropped under burst load`() =
        runBlocking {
            val relay = BlockingMessageRelay()
            val backgroundScope = ApplicationBackgroundScope()
            backgroundScopes += backgroundScope
            val hub =
                RedisRelayVehicleLocationHub(
                    delegate = InMemoryVehicleLocationHub(cellIndexer),
                    relay = relay,
                    backgroundScope = backgroundScope,
                )

            try {
                relay.start()
                assertTrue(hub.publishIfCurrent(update(vehicleId = 1).copy(assignmentId = 1L)))
                withTimeout(TEST_AWAIT_TIMEOUT) { relay.firstPublishStarted.await() }

                (2L..(RELAY_PUBLISH_QUEUE_CAPACITY + 50).toLong()).forEach { vehicleId ->
                    hub.publishIfCurrent(update(vehicleId).copy(assignmentId = vehicleId))
                }
                assertTrue(hub.markOffline(vehicleId = 2L, assignmentId = 2L))
                assertTrue(hub.markOffline(vehicleId = 9999L, assignmentId = 9999L))

                relay.releaseFirstPublish.complete(Unit)
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (
                        relay.published.count { publication ->
                            val obj = Json.parseToJsonElement(publication.message).jsonObject
                            obj["type"]?.jsonPrimitive?.content == "Offline"
                        } < 2
                    ) {
                        delay(10)
                    }
                }
                val offlineVehicleIds =
                    relay.published
                        .mapNotNull { publication ->
                            val obj = Json.parseToJsonElement(publication.message).jsonObject
                            if (obj["type"]?.jsonPrimitive?.content == "Offline") {
                                obj["vehicleId"]?.jsonPrimitive?.content?.toLong()
                            } else {
                                null
                            }
                        }.toSet()
                assertEquals(setOf(2L, 9999L), offlineVehicleIds)
            } finally {
                relay.releaseFirstPublish.complete(Unit)
                backgroundScope.cancelAndJoin()
            }
        }

    @Test
    fun `malformed relay coordinates, oversized cellId, and negative sequence are dropped`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hub = relayHub(relay)
            hub.start()
            try {
                awaitLocationSubscriptions(relay)
                val now = Instant.now().toString()
                val key1 = UUID.randomUUID()
                val key2 = UUID.randomUUID()
                val key3 = UUID.randomUUID()
                val key4 = UUID.randomUUID()
                val badPayloads =
                    listOf(
                        """{"type":"Batch","positions":[{"vehicleId":10,"vendorUserId":1,"latitude":95.0,""" +
                            """"longitude":19.0,"recordedAt":"$now","cellId":"871e35280ffffff","assignmentId":1,""" +
                            """"sharesLocationWithCustomers":true,"idempotencyKey":"$key1","locationSequence":1}]}""",
                        """{"type":"Batch","positions":[{"vehicleId":11,"vendorUserId":1,"latitude":47.5,""" +
                            """"longitude":185.0,"recordedAt":"$now","cellId":"871e35280ffffff","assignmentId":1,""" +
                            """"sharesLocationWithCustomers":true,"idempotencyKey":"$key2","locationSequence":1}]}""",
                        """{"type":"Batch","positions":[{"vehicleId":12,"vendorUserId":1,"latitude":47.5,""" +
                            """"longitude":19.0,"recordedAt":"$now","cellId":"too-long-cell-address-over-16",""" +
                            """"assignmentId":1,"sharesLocationWithCustomers":true,"idempotencyKey":"$key3",""" +
                            """"locationSequence":1}]}""",
                        """{"type":"Batch","positions":[{"vehicleId":13,"vendorUserId":1,"latitude":47.5,""" +
                            """"longitude":19.0,"recordedAt":"$now","cellId":"871e35280ffffff","assignmentId":1,""" +
                            """"sharesLocationWithCustomers":true,"idempotencyKey":"$key4","locationSequence":-1}]}""",
                    )
                badPayloads.forEach { relay.publish(VEHICLE_LOCATION_CHANNEL_V2, it) }

                val hubA = relayHub(relay)
                hubA.publish(update(vehicleId = 77))
                assertEquals(77L, pollLastKnownLocation(hub, vehicleId = 77)?.vehicleId)
                listOf(10L, 11L, 12L, 13L).forEach { badId ->
                    assertNull(hub.lastKnownLocation(badId))
                }
            } finally {
                hub.stop()
            }
        }
}
