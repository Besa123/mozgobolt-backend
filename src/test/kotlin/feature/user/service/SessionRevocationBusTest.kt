/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SessionRevocationBusTest {
    private class FakeMessageRelay(
        override val isCrossInstanceRelaySupported: Boolean = true,
        private val failPublish: Boolean = false,
    ) : MessageRelay {
        val published = CopyOnWriteArrayList<Pair<String, String>>()
        val incoming = MutableSharedFlow<String>(extraBufferCapacity = 16)

        override suspend fun publish(
            channel: String,
            message: String,
        ) {
            if (failPublish) error("relay outage")
            published += channel to message
        }

        override fun start() = Unit

        override fun stop() = Unit

        override fun subscribe(channel: String): Flow<String> = incoming
    }

    @Test
    fun `notifies matching user and family subscribers and broadcasts over relay`() =
        runBlocking {
            val relay = FakeMessageRelay()
            val bus = SessionRevocationBus(relay)

            val familyWaiter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    bus.eventsFor(userId = 7L, familyId = "fam-a").first()
                }
            val otherFamilyWaiter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(80.milliseconds) {
                        bus.eventsFor(userId = 7L, familyId = "fam-b").first()
                    }
                }

            bus.notifyFamilyRevoked(userId = 7L, familyId = "fam-a")
            assertNotNull(withTimeoutOrNull(250.milliseconds) { familyWaiter.await() })
            assertNull(otherFamilyWaiter.await())
            assertEquals(listOf("F:7:fam-a"), relay.published.map { it.second })

            val userWaiter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    bus.eventsFor(userId = 7L, familyId = "fam-b").first()
                }
            bus.notifyUserRevoked(userId = 7L)
            assertNotNull(withTimeoutOrNull(250.milliseconds) { userWaiter.await() })
            assertEquals(listOf("F:7:fam-a", "U:7"), relay.published.map { it.second })
        }

    @Test
    fun `startRelay delivers valid remote revocations and ignores malformed payloads or publish failures`() =
        runBlocking {
            val relay = FakeMessageRelay(failPublish = true)
            val bus = SessionRevocationBus(relay)
            val scope = ApplicationBackgroundScope()
            try {
                bus.startRelay(scope)
                bus.startRelay(scope) // idempotent
                repeat(50) {
                    if (relay.incoming.subscriptionCount.value > 0) return@repeat
                    delay(10.milliseconds)
                }
                assertTrue(relay.incoming.subscriptionCount.value > 0, "Expected relay subscription to be active")

                // Publish failure is logged and swallowed (does not crash caller).
                bus.notifyUserRevoked(userId = 99L)

                val userWaiter =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        bus.eventsFor(userId = 11L, familyId = "fam-x").first()
                    }
                val familyWaiter =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        bus.eventsFor(userId = 12L, familyId = "fam-y:colon").first()
                    }

                // Malformed payloads are ignored safely.
                relay.incoming.emit("garbage")
                relay.incoming.emit("U:not-a-number")
                relay.incoming.emit("F:12:")
                relay.incoming.emit("F:bad:fam")

                // Valid remote payloads wake matching subscribers.
                relay.incoming.emit("U:11")
                relay.incoming.emit("F:12:fam-y:colon")

                assertNotNull(withTimeoutOrNull(250.milliseconds) { userWaiter.await() })
                assertNotNull(withTimeoutOrNull(250.milliseconds) { familyWaiter.await() })
            } finally {
                scope.cancelAndJoin()
            }
        }
}
