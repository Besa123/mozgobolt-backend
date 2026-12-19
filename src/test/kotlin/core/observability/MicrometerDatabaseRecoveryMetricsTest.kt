/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MicrometerDatabaseRecoveryMetricsTest {
    @Test
    fun `gauges default to the no-data sentinel and reflect updates`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerDatabaseRecoveryMetrics(registry)
        val archiveLag = registry.get("mozgobolt.database.wal.archive.lag.seconds").gauge()
        val failureAge = registry.get("mozgobolt.database.wal.last.failure.age.seconds").gauge()

        assertEquals(-1.0, archiveLag.value())
        assertEquals(-1.0, failureAge.value())

        metrics.updateWalArchiveLag(42.5)
        metrics.updateWalLastFailureAge(7.0)

        assertEquals(42.5, archiveLag.value())
        assertEquals(7.0, failureAge.value())
    }

    @Test
    fun `rejects non-finite values and values below the no-data sentinel`() {
        val metrics = MicrometerDatabaseRecoveryMetrics(SimpleMeterRegistry())
        assertFailsWith<IllegalArgumentException> { metrics.updateWalArchiveLag(-2.0) }
        assertFailsWith<IllegalArgumentException> { metrics.updateWalLastFailureAge(-1.5) }
        assertFailsWith<IllegalArgumentException> { metrics.updateWalArchiveLag(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { metrics.updateWalLastFailureAge(Double.NaN) }
    }
}
