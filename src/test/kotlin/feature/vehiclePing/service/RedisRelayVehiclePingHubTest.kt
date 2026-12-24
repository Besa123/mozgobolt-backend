/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.data.messaging.FakeMessageRelay
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val TEST_AWAIT_TIMEOUT = 2.seconds

// Only bounds a negative assertion ("this never arrives") — see NEGATIVE_CHECK_BUDGET's twin in
// RedisRelayVehicleLocationHubTest for why this stays short rather than reusing TEST_AWAIT_TIMEOUT.
private val NEGATIVE_CHECK_BUDGET = 200.milliseconds

private fun notification(vehicleId: Long) =
    VehiclePingNotification(vehicleId = vehicleId, sentAt = Instant.now(), latitude = 47.4979, longitude = 19.0402)

class RedisRelayVehiclePingHubTest {
    private class BlockingMessageRelay : MessageRelay {
        override val isCrossInstanceRelaySupported = true
        val publishCount = AtomicInteger()
        val firstPublishStarted = CompletableDeferred<Unit>()
        val releasePublishes = CompletableDeferred<Unit>()

        override fun start() = Unit

        override fun stop() = Unit

        override suspend fun publish(
            channel: String,
            message: String,
        ) {
            publishCount.incrementAndGet()
            firstPublishStarted.complete(Unit)
            releasePublishes.await()
        }

        override fun subscribe(channel: String): Flow<String> = emptyFlow()
    }

    private fun relayHub(relay: FakeMessageRelay) =
        RedisRelayVehiclePingHub(
            delegate = InMemoryVehiclePingHub(),
            relay = relay,
            backgroundScope = ApplicationBackgroundScope(),
        )

    @Test
    fun `publish updates this instance's own local hub immediately`() =
        runBlocking {
            val hub = relayHub(FakeMessageRelay())
            val received = async { withTimeout(TEST_AWAIT_TIMEOUT) { hub.subscribe(vendorUserId = 1).first() } }
            yield() // one collector, one flow — a single scheduler turn is enough to attach.

            hub.publish(vendorUserId = 1, notification = notification(vehicleId = 10))

            assertEquals(10L, received.await().vehicleId)
        }

    @Test
    fun `publish relays to the shared channel`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hub = relayHub(relay)

            hub.publish(vendorUserId = 1, notification = notification(vehicleId = 7))

            withTimeout(TEST_AWAIT_TIMEOUT) {
                while (relay.published.isEmpty()) delay(10)
            }
            assertEquals(VEHICLE_PING_CHANNEL, relay.published.single().channel)
        }

    @Test
    fun `a second instance sharing the same relay receives a ping this instance published`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubA = relayHub(relay)
            val hubB = relayHub(relay)

            hubB.start()
            withTimeout(TEST_AWAIT_TIMEOUT) { relay.awaitSubscriber(VEHICLE_PING_CHANNEL) }

            val onB = async { withTimeout(TEST_AWAIT_TIMEOUT) { hubB.subscribe(vendorUserId = 5).first() } }
            yield() // this subscription runs on the test's own dispatcher — one turn attaches it.

            hubA.publish(vendorUserId = 5, notification = notification(vehicleId = 99))

            assertEquals(99L, onB.await().vehicleId)
            hubB.stop()
        }

    @Test
    fun `cross-instance ping publishers have bounded in-flight concurrency`() =
        runBlocking {
            val relay = BlockingMessageRelay()
            val backgroundScope = ApplicationBackgroundScope()
            val delegate = InMemoryVehiclePingHub()
            val hub =
                RedisRelayVehiclePingHub(
                    delegate = delegate,
                    relay = relay,
                    backgroundScope = backgroundScope,
                )
            val localEvents = Channel<Long>(Channel.UNLIMITED)
            backgroundScope.launch {
                hub.subscribe(vendorUserId = 5).collect { notification ->
                    localEvents.send(notification.vehicleId)
                }
            }
            try {
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (delegate.activeSubscriberCountForVendor(vendorUserId = 5) != 1) delay(5)
                }
                repeat(PING_RELAY_MAX_IN_FLIGHT + 1) { index ->
                    val vehicleId = index.toLong()
                    hub.publish(vendorUserId = 5, notification = notification(vehicleId))
                    assertEquals(vehicleId, withTimeout(TEST_AWAIT_TIMEOUT) { localEvents.receive() })
                }

                withTimeout(TEST_AWAIT_TIMEOUT) { relay.firstPublishStarted.await() }
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (relay.publishCount.get() < PING_RELAY_MAX_IN_FLIGHT) delay(5)
                }
                delay(NEGATIVE_CHECK_BUDGET)
                assertEquals(PING_RELAY_MAX_IN_FLIGHT, relay.publishCount.get())
            } finally {
                relay.releasePublishes.complete(Unit)
                localEvents.cancel()
                backgroundScope.cancelAndJoin()
            }
        }

    @Test
    fun `a malformed message on the relay is skipped, not fatal to the collector loop`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubB = relayHub(relay)
            hubB.start()
            withTimeout(TEST_AWAIT_TIMEOUT) { relay.awaitSubscriber(VEHICLE_PING_CHANNEL) }

            relay.publish(VEHICLE_PING_CHANNEL, "not valid json")

            val onB = async { withTimeout(TEST_AWAIT_TIMEOUT) { hubB.subscribe(vendorUserId = 5).first() } }
            yield()

            val hubA = relayHub(relay)
            hubA.publish(vendorUserId = 5, notification = notification(vehicleId = 3))

            assertEquals(3L, onB.await().vehicleId)
            hubB.stop()
        }

    @Test
    fun `stop cancels the relay-consuming loop, so a later relayed ping never arrives`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubB = relayHub(relay)
            hubB.start()
            withTimeout(TEST_AWAIT_TIMEOUT) { relay.awaitSubscriber(VEHICLE_PING_CHANNEL) }
            hubB.stop()

            val hubA = relayHub(relay)
            hubA.publish(vendorUserId = 5, notification = notification(vehicleId = 1))

            val arrivedAnyway =
                withTimeoutOrNull(NEGATIVE_CHECK_BUDGET) { hubB.subscribe(vendorUserId = 5).first() }
            assertNull(arrivedAnyway)
        }

    @Test
    fun `malformed ping relay coordinates are rejected with warning instead of reaching subscriber`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val hubB = relayHub(relay)
            hubB.start()
            withTimeout(TEST_AWAIT_TIMEOUT) { relay.awaitSubscriber(VEHICLE_PING_CHANNEL) }

            val collected = Channel<VehiclePingNotification>(Channel.UNLIMITED)
            val collector = launch { hubB.subscribe(vendorUserId = 5).collect(collected::send) }
            yield()

            val now = Instant.now().toString()
            relay.publish(
                VEHICLE_PING_CHANNEL,
                """{"vendorUserId":5,"vehicleId":99,"sentAt":"$now","latitude":91.0,"longitude":19.0}""",
            )
            relay.publish(
                VEHICLE_PING_CHANNEL,
                """{"vendorUserId":5,"vehicleId":99,"sentAt":"$now","latitude":47.5,"longitude":-181.0}""",
            )

            assertNull(withTimeoutOrNull(NEGATIVE_CHECK_BUDGET) { collected.receive() })

            val hubA = relayHub(relay)
            hubA.publish(vendorUserId = 5, notification = notification(vehicleId = 7))
            assertEquals(7L, withTimeout(TEST_AWAIT_TIMEOUT) { collected.receive() }.vehicleId)

            collector.cancel()
            hubB.stop()
        }
}
