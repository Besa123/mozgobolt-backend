/*
 * SPDX-License-Identifier: Apache-2.0
 */

// These fields deserialize trusted deployment configuration; this is not an API response model.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.core.modules

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable

internal const val DATABASE_MAINTENANCE_DISPATCHER_PARALLELISM = 2
internal const val NOTIFY_LISTENER_DISPATCHER_PARALLELISM = 1
internal const val CLAMAV_DISPATCHER_PARALLELISM = 8
internal const val S3_DISPATCHER_PARALLELISM = 16
internal const val PUSH_DISPATCHER_PARALLELISM = 16
internal const val PUBNUB_DISPATCHER_PARALLELISM = 32
internal const val EMAIL_DISPATCHER_PARALLELISM = 20
internal const val PASSWORD_BREACH_DISPATCHER_PARALLELISM = 16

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
        require(databasePoolSize in 1..MAX_DATABASE_POOL_SIZE) {
            "databasePoolSize must be in 1..$MAX_DATABASE_POOL_SIZE"
        }
        require(passwordHashConcurrency in 1..MAX_PASSWORD_HASH_CONCURRENCY) {
            "passwordHashConcurrency must be in 1..$MAX_PASSWORD_HASH_CONCURRENCY"
        }
        require(imageProcessingConcurrency in 1..MAX_IMAGE_PROCESSING_CONCURRENCY) {
            "imageProcessingConcurrency must be in 1..$MAX_IMAGE_PROCESSING_CONCURRENCY"
        }
    }

    /** Shared defaults and upper bounds for runtime-capacity configuration. */
    companion object {
        /** HikariCP's default maximum pool size. */
        const val DEFAULT_DATABASE_POOL_SIZE = 10

        /** Upper bound preventing accidental pool exhaustion per process. */
        const val MAX_DATABASE_POOL_SIZE = 200

        /** Upper bound for simultaneous Argon2 password hashes per process. */
        const val MAX_PASSWORD_HASH_CONCURRENCY = 32

        /** Upper bound for simultaneous image-processing operations per process. */
        const val MAX_IMAGE_PROCESSING_CONCURRENCY = 32

        /** Hashing default capped at two to bound Argon2 memory use and leave CPU for live requests. */
        val DEFAULT_PASSWORD_HASH_CONCURRENCY: Int
            get() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)

        /** Half the cores, leaving the other half of [Dispatchers.Default] for latency-sensitive work. */
        val DEFAULT_CPU_BOUND_CONCURRENCY: Int
            get() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, MAX_IMAGE_PROCESSING_CONCURRENCY)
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
        clamAv = Dispatchers.IO.limitedParallelism(CLAMAV_DISPATCHER_PARALLELISM, "clamav"),
        s3 = Dispatchers.IO.limitedParallelism(S3_DISPATCHER_PARALLELISM, "s3"),
        push = Dispatchers.IO.limitedParallelism(PUSH_DISPATCHER_PARALLELISM, "fcm-push"),
        pubNub = Dispatchers.IO.limitedParallelism(PUBNUB_DISPATCHER_PARALLELISM, "pubnub"),
        email = Dispatchers.IO.limitedParallelism(EMAIL_DISPATCHER_PARALLELISM, "email"),
        passwordBreach = Dispatchers.IO.limitedParallelism(PASSWORD_BREACH_DISPATCHER_PARALLELISM, "hibp"),
        databaseMaintenance =
            Dispatchers.IO.limitedParallelism(DATABASE_MAINTENANCE_DISPATCHER_PARALLELISM, "db-maintenance"),
        notifyListener =
            Dispatchers.IO.limitedParallelism(NOTIFY_LISTENER_DISPATCHER_PARALLELISM, "pg-notify"),
    )

/** Dispatcher views created from [RuntimeCapacityConfig] for one application instance. */
@Suppress("InjectDispatcher") // Default views keep test construction concise without leaking shared pools.
data class RuntimeExecutionDispatchers(
    /** Dispatcher for blocking JDBC work. */
    val database: CoroutineDispatcher,
    /** Dispatcher view for CPU- and memory-intensive Argon2 operations. */
    val passwordHashing: CoroutineDispatcher,
    /** Dispatcher view for CPU- and memory-intensive image processing. */
    val imageProcessing: CoroutineDispatcher,
    /** Dispatcher view for blocking ClamAV socket I/O. */
    val clamAv: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(CLAMAV_DISPATCHER_PARALLELISM, "clamav"),
    /** Dispatcher view for blocking S3 object-storage SDK calls. */
    val s3: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(S3_DISPATCHER_PARALLELISM, "s3"),
    /** Dispatcher view for blocking FCM push notification SDK calls. */
    val push: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(PUSH_DISPATCHER_PARALLELISM, "fcm-push"),
    /** Dispatcher view for blocking PubNub SDK calls. */
    val pubNub: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(PUBNUB_DISPATCHER_PARALLELISM, "pubnub"),
    /** Dispatcher view for blocking Resend email SDK calls. */
    val email: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(EMAIL_DISPATCHER_PARALLELISM, "email"),
    /** Dispatcher view for blocking Have I Been Pwned HTTP calls. */
    val passwordBreach: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(PASSWORD_BREACH_DISPATCHER_PARALLELISM, "hibp"),
    /** Dispatcher view for background partition maintenance DDL on the separate maintenance pool. */
    val databaseMaintenance: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(DATABASE_MAINTENANCE_DISPATCHER_PARALLELISM, "db-maintenance"),
    /** Dedicated single-slot dispatcher for the long-lived PostgreSQL LISTEN/NOTIFY connection. */
    val notifyListener: CoroutineDispatcher =
        Dispatchers.IO.limitedParallelism(NOTIFY_LISTENER_DISPATCHER_PARALLELISM, "pg-notify"),
)
