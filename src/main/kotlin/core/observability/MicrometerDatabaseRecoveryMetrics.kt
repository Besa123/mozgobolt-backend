/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.atomic.AtomicReference
import java.util.function.ToDoubleFunction

/** Prometheus-backed implementation of the data-safety WAL-freshness gauges. */
class MicrometerDatabaseRecoveryMetrics(
    registry: MeterRegistry,
) : DatabaseRecoveryMetrics {
    private val walArchiveLagSeconds = AtomicReference(-1.0)
    private val walLastFailureAgeSeconds = AtomicReference(-1.0)

    init {
        Gauge
            .builder(
                "mozgobolt.database.wal.archive.lag.seconds",
                walArchiveLagSeconds,
                ToDoubleFunction(AtomicReference<Double>::get),
            )
            .baseUnit("seconds")
            .description("Age of the last successful WAL archive; -1 when archiving is not active or unknown")
            .register(registry)

        Gauge
            .builder(
                "mozgobolt.database.wal.last.failure.age.seconds",
                walLastFailureAgeSeconds,
                ToDoubleFunction(AtomicReference<Double>::get),
            )
            .baseUnit("seconds")
            .description("Age of the last WAL archiver failure; -1 when no failure has been recorded")
            .register(registry)
    }

    override fun updateWalArchiveLag(seconds: Double) {
        require(seconds.isFinite() && seconds >= -1.0) { "WAL archive lag must be finite and >= -1.0" }
        walArchiveLagSeconds.set(seconds)
    }

    override fun updateWalLastFailureAge(seconds: Double) {
        require(seconds.isFinite() && seconds >= -1.0) { "WAL last failure age must be finite and >= -1.0" }
        walLastFailureAgeSeconds.set(seconds)
    }
}
