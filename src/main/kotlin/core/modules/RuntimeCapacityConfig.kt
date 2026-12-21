/*
 * SPDX-License-Identifier: Apache-2.0
 */

// These fields deserialize trusted deployment configuration; this is not an API response model.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.core.modules

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable

/**
 * Per-instance resource limits. These are starting points, not throughput guarantees.
 *
 * HikariCP gives `((databaseCpuCores * 2) + effectiveSpindleCount)` as an initial heuristic, then
 * recommends testing nearby sizes. Database resources, storage behavior, replica count, and server
 * connection limits are deployment-specific, so the pool size stays configurable.
 *
 * Password hashing is memory-heavy and shares [Dispatchers.Default] with request handling, telemetry,
 * and live-map fan-out. A local mixed auth/live workload reduced live tail latency and peak RSS with
 * hash concurrency 2 versus the previous half-core default, while login p95 increased by about 0.5 s;
 * password hashing therefore defaults to at most 2 and remains configurable. Image processing keeps
 * the half-core default: a separate local 4K-image test showed higher isolated throughput at that
 * concurrency. These are starting points, not deployment guarantees, and both workloads can overlap.
 *
 * @see <a href="https://github.com/brettwooldridge/HikariCP/wiki/About-Pool-Sizing">HikariCP pool sizing</a>
 */
@Serializable
data class RuntimeCapacityConfig(
    /** Maximum simultaneous Hikari connections for this backend process. */
    val databasePoolSize: Int = DEFAULT_DATABASE_POOL_SIZE,
    /** Maximum simultaneous password-hashing operations; bounded by default to protect live request work. */
    val passwordHashConcurrency: Int = DEFAULT_PASSWORD_HASH_CONCURRENCY,
    /** Maximum simultaneous CPU-bound image-processing operations for this backend process. */
    val imageProcessingConcurrency: Int = DEFAULT_CPU_BOUND_CONCURRENCY,
) {
    init {
        require(databasePoolSize > 0) { "databasePoolSize must be greater than zero" }
        require(passwordHashConcurrency > 0) { "passwordHashConcurrency must be greater than zero" }
        require(imageProcessingConcurrency > 0) { "imageProcessingConcurrency must be greater than zero" }
    }

    /** Shared defaults for runtime-capacity configuration. */
    companion object {
        /** HikariCP's default maximum pool size. */
        const val DEFAULT_DATABASE_POOL_SIZE = 10

        /** Hashing default capped at two to bound Argon2 memory use and leave CPU for live requests. */
        val DEFAULT_PASSWORD_HASH_CONCURRENCY: Int
            get() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)

        /** Half the cores, leaving the other half of [Dispatchers.Default] for latency-sensitive work. */
        val DEFAULT_CPU_BOUND_CONCURRENCY: Int get() = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
    }
}

/**
 * Creates dispatcher views once per application instance. Database pool limits are also enforced
 * by Hikari; dispatcher parallelism is not a permit held for the lifetime of a suspended transaction.
 */
@Suppress("InjectDispatcher") // Dispatchers are created at the application infrastructure boundary.
fun RuntimeCapacityConfig.createDispatchers(): RuntimeExecutionDispatchers =
    RuntimeExecutionDispatchers(
        database = Dispatchers.IO.limitedParallelism(databasePoolSize, "db"),
        passwordHashing = Dispatchers.IO.limitedParallelism(passwordHashConcurrency, "argon2"),
        imageProcessing = Dispatchers.IO.limitedParallelism(imageProcessingConcurrency, "image-io"),
    )

/** Dispatcher views created from [RuntimeCapacityConfig] for one application instance. */
data class RuntimeExecutionDispatchers(
    /** Dispatcher for blocking JDBC work. */
    val database: CoroutineDispatcher,
    /** Dispatcher view for CPU- and memory-intensive Argon2 operations. */
    val passwordHashing: CoroutineDispatcher,
    /** Dispatcher view for CPU- and memory-intensive image processing. */
    val imageProcessing: CoroutineDispatcher,
)
