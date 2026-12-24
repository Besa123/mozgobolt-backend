/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.feature.sync.domain.model.SyncHint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InMemorySyncEventHubTest {
    @Test
    fun `a subscriber receives a published event for its own user id`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val received = async { hub.subscribe(1).first() }
            yield()

            hub.publish(1, 42L)

            assertEquals(42L, received.await().eventId)
        }

    @Test
    fun `publishing for one user never reaches another user's subscriber`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val user1Received = async { hub.subscribe(1).first() }
            val user2Received = async { hub.subscribe(2).first() }
            yield()

            hub.publish(1, 42L)
            hub.publish(2, 99L)

            assertEquals(42L, user1Received.await().eventId)
            assertEquals(99L, user2Received.await().eventId)
        }

    @Test
    fun `two devices logged into the same user both receive the same published hint`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            // Same user id subscribed twice, standing in for two devices (e.g. phone + tablet)
            // signed into one account — the hub has no concept of "device," only "user."
            val device1Received = async { hub.subscribe(1).first() }
            val device2Received = async { hub.subscribe(1).first() }
            yield()
            assertEquals(1, hub.activeUserChannelCount)

            hub.publish(1, 42L)

            assertEquals(42L, device1Received.await().eventId)
            assertEquals(42L, device2Received.await().eventId)
            assertEquals(0, hub.activeUserChannelCount)
        }

    @Test
    fun `many devices receive their user hint without waking an unrelated account`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val deviceCount = 32
            val devices = List(deviceCount) { async { hub.subscribe(1).first() } }
            val unrelatedDevice = async { hub.subscribe(2).first() }
            withTimeout(5.seconds) {
                while (hub.activeSubscriberCountForUser(1) != deviceCount ||
                    hub.activeSubscriberCountForUser(2) != 1
                ) {
                    delay(1)
                }
            }

            hub.publish(1, 42L, originDeviceId = "writer-device")

            val hints = devices.awaitAll()
            assertTrue(hints.all { it.eventId == 42L && it.originDeviceId == "writer-device" })
            assertTrue(unrelatedDevice.isActive, "another account must not receive this user's hint")

            hub.publish(2, 99L, originDeviceId = "other-writer")
            assertEquals(99L, unrelatedDevice.await().eventId)
            assertEquals(0, hub.activeUserChannelCount)
        }

    @Test
    fun `slow subscriber retains the newest cursor hint during a burst`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val firstHint = CompletableDeferred<SyncHint>()
            val releaseSubscriber = CompletableDeferred<Unit>()
            val afterBurst = CompletableDeferred<SyncHint>()
            val subscriber =
                launch {
                    var isFirstHint = true
                    hub.subscribe(1).collect { hint ->
                        if (isFirstHint) {
                            isFirstHint = false
                            firstHint.complete(hint)
                            releaseSubscriber.await()
                        } else {
                            afterBurst.complete(hint)
                        }
                    }
                }

            try {
                withTimeout(5.seconds) {
                    while (hub.activeSubscriberCountForUser(1) != 1) yield()
                }
                hub.publish(1, 1L)
                assertEquals(1L, withTimeout(5.seconds) { firstHint.await() }.eventId)

                (2L..100L).forEach { eventId -> hub.publish(1, eventId) }
                releaseSubscriber.complete(Unit)

                assertEquals(100L, withTimeout(5.seconds) { afterBurst.await() }.eventId)
            } finally {
                releaseSubscriber.complete(Unit)
                subscriber.cancelAndJoin()
            }

            assertEquals(0, hub.activeUserChannelCount)
        }

    @Test
    fun `cancelling the last live subscriber releases its per-user channel`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val subscriber = launch { hub.subscribe(1).collect {} }
            yield()
            assertEquals(1, hub.activeUserChannelCount)

            subscriber.cancelAndJoin()

            assertEquals(0, hub.activeUserChannelCount)
        }

    @Test
    fun `publishing with an origin device id is carried through to the subscriber`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val received = async { hub.subscribe(1).first() }
            yield()

            hub.publish(1, 42L, originDeviceId = "device-A")

            val hint = received.await()
            assertEquals(42L, hint.eventId)
            assertEquals("device-A", hint.originDeviceId)
        }

    @Test
    fun `publishing with no origin device id leaves it null`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val received = async { hub.subscribe(1).first() }
            yield()

            hub.publish(1, 42L)

            assertNull(received.await().originDeviceId)
        }

    @Test
    fun `publishing with no subscriber is a no-op, not an error`() {
        val hub = InMemorySyncEventHub()

        hub.publish(1, 42L)
        // No assertion needed beyond "this doesn't throw" — there's no subscriber to observe it,
        // and that's the whole point: a hint that's dropped is never a correctness problem.
        assertEquals(0, hub.activeUserChannelCount)
    }

    @Test
    fun `own-device mutation after an unconsumed foreign hint preserves wake-up with null origin`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val firstHint = CompletableDeferred<SyncHint>()
            val releaseSubscriber = CompletableDeferred<Unit>()
            val coalescedHint = CompletableDeferred<SyncHint>()
            val subscriber =
                launch {
                    var seenFirst = false
                    hub.subscribe(1).collect { hint ->
                        if (!seenFirst) {
                            seenFirst = true
                            firstHint.complete(hint)
                            releaseSubscriber.await()
                        } else {
                            coalescedHint.complete(hint)
                        }
                    }
                }

            try {
                withTimeout(5.seconds) {
                    while (hub.activeSubscriberCountForUser(1) != 1) yield()
                }
                hub.publish(1, 1L, originDeviceId = "device-A")
                assertEquals(1L, withTimeout(5.seconds) { firstHint.await() }.eventId)

                hub.publish(1, 2L, originDeviceId = "device-B")
                hub.publish(1, 3L, originDeviceId = "device-A")
                releaseSubscriber.complete(Unit)

                val received = withTimeout(5.seconds) { coalescedHint.await() }
                assertEquals(3L, received.eventId)
                assertNull(received.originDeviceId)
            } finally {
                releaseSubscriber.complete(Unit)
                subscriber.cancelAndJoin()
            }
        }

    @Test
    fun `multiple unconsumed mutations from the same device retain that origin device id`() =
        runBlocking {
            val hub = InMemorySyncEventHub()
            val firstHint = CompletableDeferred<SyncHint>()
            val releaseSubscriber = CompletableDeferred<Unit>()
            val coalescedHint = CompletableDeferred<SyncHint>()
            val subscriber =
                launch {
                    var seenFirst = false
                    hub.subscribe(1).collect { hint ->
                        if (!seenFirst) {
                            seenFirst = true
                            firstHint.complete(hint)
                            releaseSubscriber.await()
                        } else {
                            coalescedHint.complete(hint)
                        }
                    }
                }

            try {
                withTimeout(5.seconds) {
                    while (hub.activeSubscriberCountForUser(1) != 1) yield()
                }
                hub.publish(1, 1L, originDeviceId = "device-A")
                assertEquals(1L, withTimeout(5.seconds) { firstHint.await() }.eventId)

                hub.publish(1, 2L, originDeviceId = "device-A")
                hub.publish(1, 3L, originDeviceId = "device-A")
                releaseSubscriber.complete(Unit)

                val received = withTimeout(5.seconds) { coalescedHint.await() }
                assertEquals(3L, received.eventId)
                assertEquals("device-A", received.originDeviceId)
            } finally {
                releaseSubscriber.complete(Unit)
                subscriber.cancelAndJoin()
            }
        }
}
