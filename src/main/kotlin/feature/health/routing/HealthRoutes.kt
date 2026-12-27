/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.health.routing

import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.MESSAGE_RELAY_ATTRIBUTE
import com.mozgobolt.core.modules.plugin.RATE_LIMIT_STORE_ATTRIBUTE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.runSuspendWithFailureCleanup
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}
private const val STATUS_KEY = "status"
private const val DB_READINESS_TIMEOUT_SECONDS = 3
private val DEFAULT_READINESS_CACHE_TTL = 2.seconds
private val securityTxtContent: String = loadSecurityTxt()

private fun loadSecurityTxt(): String {
    val stream =
        checkNotNull(ProblemDetails::class.java.classLoader.getResourceAsStream("well-known/security.txt")) {
            "Missing classpath resource well-known/security.txt"
        }
    return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
}

fun Route.infrastructureRoutes(
    dataSource: DataSource,
    ioDispatcher: CoroutineDispatcher,
    cacheTtl: Duration = DEFAULT_READINESS_CACHE_TTL,
    timeSource: TimeSource = TimeSource.Monotonic,
) {
    infrastructureRoutes(
        cacheTtl = cacheTtl,
        timeSource = timeSource,
        checkDatabaseReady = {
            runInterruptible(ioDispatcher) {
                dataSource.connection.use { connection ->
                    connection.isValid(DB_READINESS_TIMEOUT_SECONDS)
                }
            }
        },
    )
}

fun Route.infrastructureRoutes(
    cacheTtl: Duration = DEFAULT_READINESS_CACHE_TTL,
    timeSource: TimeSource = TimeSource.Monotonic,
    checkDatabaseReady: suspend () -> Boolean,
) {
    require(!cacheTtl.isNegative()) { "cacheTtl must be non-negative" }
    val readinessCache = ReadinessProbeCache(cacheTtl, timeSource)

    get("/health") {
        call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "healthy"))
    }

    get("/.well-known/security.txt") {
        call.respondText(
            text = securityTxtContent,
            contentType = ContentType.Text.Plain.withCharset(Charsets.UTF_8),
            status = HttpStatusCode.OK,
        )
    }

    get("/startup") {
        val lifecycle = call.application.attributes.getOrNull(APP_LIFECYCLE_ATTRIBUTE)
        if (lifecycle == null || lifecycle.isStarted) {
            call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "started"))
        } else {
            call.respondProblem(status = HttpStatusCode.ServiceUnavailable, code = "STARTING")
        }
    }

    get("/ready") {
        val lifecycle = call.application.attributes.getOrNull(APP_LIFECYCLE_ATTRIBUTE)
        val unavailableCode =
            when {
                lifecycle?.isDraining == true -> "SERVER_DRAINING"
                lifecycle != null && !lifecycle.isStarted -> "STARTING"
                else -> probeCachedReadinessUnavailableCode(call, readinessCache, checkDatabaseReady)
            }
        if (unavailableCode == null) {
            call.respond(HttpStatusCode.OK, mapOf(STATUS_KEY to "ready"))
        } else {
            call.respondProblem(status = HttpStatusCode.ServiceUnavailable, code = unavailableCode)
        }
    }
}

private class ReadinessProbeCache(
    private val cacheTtl: Duration,
    private val timeSource: TimeSource,
) {
    private val mutex = Mutex()
    private var cachedResult: CachedReadiness? = null
    private var inFlightProbe: CompletableDeferred<Boolean?>? = null

    suspend fun getOrProbe(probe: suspend () -> Boolean): Boolean {
        if (!cacheTtl.isPositive()) return probe()

        var isReadyResult: Boolean? = null
        while (isReadyResult == null) {
            isReadyResult =
                when (val slot = acquireSlot()) {
                    is ProbeSlot.Cached -> slot.isReady
                    is ProbeSlot.Leader -> runAsLeader(slot.deferred, probe)
                    is ProbeSlot.Join -> slot.deferred.await()
                }
        }
        return isReadyResult
    }

    @Suppress("RedundantSuspendModifier") // Detekt K1 misses suspend calls inside inline mutex.withLock.
    private suspend fun acquireSlot(): ProbeSlot =
        mutex.withLock {
            val cached = cachedResult
            val inFlight = inFlightProbe
            when {
                cached != null && cached.recordedAt.elapsedNow() < cacheTtl -> {
                    ProbeSlot.Cached(cached.isReady)
                }

                inFlight != null -> {
                    ProbeSlot.Join(inFlight)
                }

                else -> {
                    val deferred = CompletableDeferred<Boolean?>()
                    inFlightProbe = deferred
                    ProbeSlot.Leader(deferred)
                }
            }
        }

    private suspend fun runAsLeader(
        deferred: CompletableDeferred<Boolean?>,
        probe: suspend () -> Boolean,
    ): Boolean {
        val isReady: Boolean =
            runSuspendWithFailureCleanup(
                cleanupTimeout = DEFAULT_READINESS_CACHE_TTL,
                onFailureOrCancellation = {
                    clearInFlight(deferred)
                    deferred.complete(null)
                },
            ) {
                probe().also { outcome -> recordProbeOutcome(deferred, outcome) }
            }
        deferred.complete(isReady)
        return isReady
    }

    @Suppress("RedundantSuspendModifier") // Detekt K1 misses suspend calls inside withContext/mutex.withLock.
    private suspend fun recordProbeOutcome(
        deferred: CompletableDeferred<Boolean?>,
        isReady: Boolean,
    ) {
        withContext(NonCancellable) {
            mutex.withLock {
                if (inFlightProbe === deferred) {
                    inFlightProbe = null
                }
                cachedResult = CachedReadiness(timeSource.markNow(), isReady)
            }
        }
    }

    @Suppress("RedundantSuspendModifier") // Detekt K1 misses suspend calls inside withContext/mutex.withLock.
    private suspend fun clearInFlight(deferred: CompletableDeferred<Boolean?>) {
        withContext(NonCancellable) {
            mutex.withLock {
                if (inFlightProbe === deferred) {
                    inFlightProbe = null
                }
            }
        }
    }

    private data class CachedReadiness(
        val recordedAt: TimeMark,
        val isReady: Boolean,
    )

    private sealed interface ProbeSlot {
        data class Cached(
            val isReady: Boolean,
        ) : ProbeSlot

        data class Leader(
            val deferred: CompletableDeferred<Boolean?>,
        ) : ProbeSlot

        data class Join(
            val deferred: CompletableDeferred<Boolean?>,
        ) : ProbeSlot
    }
}

private suspend fun probeCachedReadinessUnavailableCode(
    call: ApplicationCall,
    readinessCache: ReadinessProbeCache,
    checkDatabaseReady: suspend () -> Boolean,
): String? {
    val isReady =
        readinessCache.getOrProbe {
            probeDependenciesReady(call, checkDatabaseReady)
        }
    return if (isReady) null else "NOT_READY"
}

private suspend fun probeDependenciesReady(
    call: ApplicationCall,
    checkDatabaseReady: suspend () -> Boolean,
): Boolean {
    val isDatabaseReady = probeDatabaseReadiness(checkDatabaseReady)
    val isSharedRateLimitStoreReady = probeSharedRateLimitStore(call)
    val messageRelay =
        call.application.attributes
            .getOrNull(MESSAGE_RELAY_ATTRIBUTE)
    val isMessageRelayReady = messageRelay?.isReady != false
    val failureReason =
        when {
            !isDatabaseReady -> "DATABASE_UNAVAILABLE"
            !isSharedRateLimitStoreReady -> "RATE_LIMIT_STORE_UNAVAILABLE"
            !isMessageRelayReady -> "MESSAGE_RELAY_UNAVAILABLE"
            else -> null
        }
    if (failureReason != null) {
        logger.warn { "Readiness probe failed: $failureReason" }
        return false
    }
    return true
}

private suspend fun probeDatabaseReadiness(checkDatabaseReady: suspend () -> Boolean): Boolean =
    runSuspendCatching { checkDatabaseReady() }
        .onError { logger.warn(it) { "Readiness check database probe failed" } }
        .getOrElse { false }

private suspend fun probeSharedRateLimitStore(call: ApplicationCall): Boolean {
    val rateLimitStore = call.application.attributes.getOrNull(RATE_LIMIT_STORE_ATTRIBUTE) ?: return true
    val result =
        runSuspendCatching { rateLimitStore.ping() }
            .map { true }
            .onError { failure ->
                logger.warn {
                    "Readiness check shared rate-limit backend failed (${failure.javaClass.simpleName})"
                }
            }
    return result.getOrElse { false }
}
