/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.securityprobe

import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.loadtest.forwardedFor
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

private const val HTTP_OK = 200
private const val HTTP_TOO_MANY_REQUESTS = 429

// One more than the documented AUTH_LIMIT (5/min), API_LIMIT (60/min), and per-user SSE cap (6).
private const val AUTH_LIMIT_PER_MINUTE = 5
private const val API_LIMIT_PER_MINUTE = 60
private const val MAX_SSE_CONNECTIONS_PER_USER = 6
private val SSE_CONNECT_TIMEOUT = 5.seconds

/**
 * Checks the two documented rate limits CLAUDE.md commits to (OWASP API4:2023, Unrestricted
 * Resource Consumption): `AUTH_LIMIT` 5/min per source IP and `API_LIMIT` 60/min per authenticated
 * user. Both are exercised end to end over HTTP against the real limiter, not by reading
 * `RateLimitConfig.kt` and restating its numbers back at it.
 */
internal suspend fun rateLimitProbes(
    api: ProbeApi,
    sseHttp: HttpClient,
    baseUrl: String,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> =
    listOf(
        probe(
            ProbeCategory.UNRESTRICTED_RESOURCE_CONSUMPTION,
            "the per-source-IP auth rate limit allows exactly its documented quota, then rejects",
            "$AUTH_LIMIT_PER_MINUTE logins from one address all succeed; the very next one from the same " +
                "address within the window -> 429",
        ) {
            val account = accounts.register("BUYER")
            val address = "198.51.100.${(1..254).random()}"
            val headers = mapOf("X-Forwarded-For" to forwardedFor(address))
            val statuses =
                (1..AUTH_LIMIT_PER_MINUTE + 1).map {
                    api
                        .postJson(
                            "/api/v1/auth/login",
                            json =
                                JsonObject(
                                    mapOf(
                                        "email" to JsonPrimitive(account.email),
                                        "password" to JsonPrimitive(account.password),
                                    ),
                                ).toString(),
                            headers = headers,
                        ).status
                }
            val allowed = statuses.take(AUTH_LIMIT_PER_MINUTE)
            val overflow = statuses.last()
            when {
                allowed.any { it != HTTP_OK } -> {
                    fail("a login within the documented quota was rejected: $statuses")
                }

                overflow != HTTP_TOO_MANY_REQUESTS -> {
                    fail(
                        "the login past the documented quota was not rate-limited: $statuses",
                    )
                }

                else -> {
                    pass()
                }
            }
        },
        probe(
            ProbeCategory.UNRESTRICTED_RESOURCE_CONSUMPTION,
            "the per-authenticated-user API rate limit allows exactly its documented quota, then rejects",
            "$API_LIMIT_PER_MINUTE telemetry requests from one vendor all pass the rate limiter (whatever their " +
                "own business-logic outcome); the next one within the window -> 429",
        ) {
            val vendor = accounts.register("VENDOR")
            val statuses =
                coroutineScope {
                    (1..API_LIMIT_PER_MINUTE + 1)
                        .map {
                            async {
                                api
                                    .postJson(
                                        "/api/v1/vehicle-tracking/telemetry",
                                        minimalTelemetryBody(),
                                        vendor.accessToken,
                                    ).status
                            }
                        }.awaitAll()
                }
            val rateLimited = statuses.count { it == HTTP_TOO_MANY_REQUESTS }
            if (rateLimited >= 1) pass() else fail("none of ${statuses.size} requests were rate-limited: $statuses")
        },
        ssePerUserConnectionCapProbe(api, sseHttp, baseUrl, accounts),
    )

private suspend fun ssePerUserConnectionCapProbe(
    api: ProbeApi,
    sseHttp: HttpClient,
    baseUrl: String,
    accounts: ProbeAccountFactory,
): ProbeOutcome =
    probe(
        ProbeCategory.UNRESTRICTED_RESOURCE_CONSUMPTION,
        "per-user concurrent SSE connection cap rejects the 7th stream with 429 TOO_MANY_SSE_CONNECTIONS",
        "opening $MAX_SSE_CONNECTIONS_PER_USER concurrent GET /sync/live streams succeeds; " +
            "the 7th -> 429 TOO_MANY_SSE_CONNECTIONS",
    ) {
        val account = accounts.register("BUYER")
        coroutineScope {
            val connectedSignals = List(MAX_SSE_CONNECTIONS_PER_USER) { CompletableDeferred<Unit>() }
            val streamJobs =
                connectedSignals.map { signal ->
                    launchSseHoldStream(sseHttp, baseUrl, account.accessToken, signal)
                }
            try {
                val allConnected =
                    withTimeoutOrNull(SSE_CONNECT_TIMEOUT) {
                        connectedSignals.forEach { signal -> signal.await() }
                        true
                    } == true
                if (!allConnected) {
                    return@coroutineScope fail(
                        "could not establish $MAX_SSE_CONNECTIONS_PER_USER concurrent SSE streams",
                    )
                }
                val overflow = api.get("/api/v1/sync/live", accessToken = account.accessToken)
                when {
                    overflow.status != HTTP_TOO_MANY_REQUESTS -> {
                        fail("expected 429 on 7th SSE connection, got HTTP ${overflow.status} ${overflow.body}")
                    }

                    overflow.stringField("code") != "TOO_MANY_SSE_CONNECTIONS" -> {
                        fail("expected TOO_MANY_SSE_CONNECTIONS, got ${overflow.body}")
                    }

                    else -> {
                        pass()
                    }
                }
            } finally {
                streamJobs.forEach { job -> job.cancel() }
            }
        }
    }

private fun CoroutineScope.launchSseHoldStream(
    sseHttp: HttpClient,
    baseUrl: String,
    accessToken: String,
    connectedSignal: CompletableDeferred<Unit>,
): Job =
    launch {
        runSuspendCatching {
            sseHttp.sse(request = {
                url("$baseUrl/api/v1/sync/live")
                bearerAuth(accessToken)
            }) {
                connectedSignal.complete(Unit)
                incoming.collect { }
            }
        }
    }

private fun minimalTelemetryBody(): String =
    JsonObject(
        mapOf(
            "points" to
                JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "latitude" to JsonPrimitive(0.0),
                                "longitude" to JsonPrimitive(0.0),
                                "recordedAt" to JsonPrimitive(Instant.now().toString()),
                            ),
                        ),
                    ),
                ),
        ),
    ).toString()
