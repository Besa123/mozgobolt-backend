/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.data.messaging.NoOpMessageRelay
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Shared Design-by-Contract LSP suite for [VehiclePingHub] implementations. */
abstract class VehiclePingHubContractTest {
    protected abstract fun createHub(): VehiclePingHub

    @Test
    fun `published ping reaches subscribed vendor and stays isolated from other vendors`() {
        runBlocking {
            val hub = createHub()
            val expected =
                VehiclePingNotification(
                    vehicleId = 42L,
                    sentAt = Instant.parse("2026-06-01T10:00:00Z"),
                    latitude = 47.4979,
                    longitude = 19.0402,
                )
            val other = expected.copy(vehicleId = 99L)

            val received = async { withTimeout(5.seconds) { hub.subscribe(vendorUserId = 10L).first() } }
            yield()

            hub.publish(vendorUserId = 20L, notification = other)
            hub.publish(vendorUserId = 10L, notification = expected)

            assertEquals(expected, received.await())
        }
    }

    @Test
    fun `multiple subscribers for the same vendor each receive the same published ping`() {
        runBlocking {
            val hub = createHub()
            val expected =
                VehiclePingNotification(
                    vehicleId = 7L,
                    sentAt = Instant.parse("2026-06-01T10:05:00Z"),
                    latitude = 47.50,
                    longitude = 19.05,
                )

            val subA = async { withTimeout(5.seconds) { hub.subscribe(vendorUserId = 11L).first() } }
            val subB = async { withTimeout(5.seconds) { hub.subscribe(vendorUserId = 11L).first() } }
            yield()

            hub.publish(vendorUserId = 11L, notification = expected)

            assertEquals(expected, subA.await())
            assertEquals(expected, subB.await())
        }
    }
}

class InMemoryVehiclePingHubContractTest : VehiclePingHubContractTest() {
    override fun createHub(): VehiclePingHub = InMemoryVehiclePingHub()
}

class RedisRelayVehiclePingHubContractTest : VehiclePingHubContractTest() {
    override fun createHub(): VehiclePingHub =
        RedisRelayVehiclePingHub(
            delegate = InMemoryVehiclePingHub(),
            relay = NoOpMessageRelay(),
            backgroundScope = ApplicationBackgroundScope(),
        )
}
