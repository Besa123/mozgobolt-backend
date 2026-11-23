/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class VehicleLocationHubMaintenanceSweeperTest {
    @Test
    fun `nonpositive and infinite sweep intervals are rejected`() {
        val backgroundScope = ApplicationBackgroundScope()
        val hub = InMemoryVehicleLocationHub(H3CellIndexer())
        try {
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(
                    hub = hub,
                    backgroundScope = backgroundScope,
                    sweepInterval = Duration.ZERO,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(
                    hub = hub,
                    backgroundScope = backgroundScope,
                    sweepInterval = Duration.INFINITE,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(
                    hub = hub,
                    backgroundScope = backgroundScope,
                    initialDelay = (-1).milliseconds,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                VehicleLocationHubMaintenanceSweeper(
                    hub = hub,
                    backgroundScope = backgroundScope,
                    initialDelay = Duration.INFINITE,
                )
            }
        } finally {
            backgroundScope.cancel()
        }
    }
}
