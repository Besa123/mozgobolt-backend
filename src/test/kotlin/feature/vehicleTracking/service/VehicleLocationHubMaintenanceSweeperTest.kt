/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class VehicleLocationHubMaintenanceSweeperTest {
    @Test
    fun `constructor rejects invalid sweepInterval or negative initialDelay`() {
        val hub = InMemoryVehicleLocationHub(H3CellIndexer())
        val scope = ApplicationBackgroundScope()
        try {
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(hub, scope, sweepInterval = Duration.ZERO)
            }
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(hub, scope, sweepInterval = Duration.INFINITE)
            }
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(
                    hub,
                    scope,
                    sweepInterval = 1.seconds,
                    initialDelay = (-1).seconds,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(
                    hub,
                    scope,
                    sweepInterval = 1.seconds,
                    initialDelay = Duration.INFINITE,
                )
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `start is idempotent, evicts expired fences periodically, and stops cleanly`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(H3CellIndexer())
            synchronized(hub.stateLock) {
                hub.assignmentFences[42L] =
                    InMemoryVehicleLocationHub.AssignmentFence(
                        assignmentId = 100L,
                        isEnded = true,
                        updatedAtNanos = System.nanoTime() - ASSIGNMENT_FENCE_RETENTION_NANOS - 1_000_000_000L,
                        sharesLocationWithCustomers = false,
                        lastLocationSequence = 1L,
                    )
            }
            assertEquals(1, synchronized(hub.stateLock) { hub.assignmentFences.size })

            val scope = ApplicationBackgroundScope()
            try {
                val sweeper =
                    VehicleLocationHubMaintenanceSweeper(
                        hub = hub,
                        backgroundScope = scope,
                        sweepInterval = 20.milliseconds,
                        initialDelay = 10.milliseconds,
                    )
                sweeper.start()
                sweeper.start() // idempotent while active
                repeat(50) {
                    if (synchronized(hub.stateLock) { hub.assignmentFences.isEmpty() }) return@repeat
                    delay(15.milliseconds)
                }
                assertTrue(
                    synchronized(hub.stateLock) { hub.assignmentFences.isEmpty() },
                    "Expected sweeper to evict expired assignment fence",
                )
                sweeper.stop()
            } finally {
                scope.cancelAndJoin()
            }
        }
}
