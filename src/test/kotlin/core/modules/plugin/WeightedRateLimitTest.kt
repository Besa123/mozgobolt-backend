/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.loadMigrationDatabaseConfig
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WeightedRateLimitTest {
    @Test
    fun `gcra limiter enforces weighted consumption and avoids 2x boundary burst`() {
        val now = AtomicLong(0L)
        val limiter = InMemoryGcraLimiter(clockMillis = now::get)
        val window = 60.seconds

        assertIs<RateLimiter.State.Available>(limiter.tryConsume("user:1", limit = 60, window = window, weight = 30))
        assertIs<RateLimiter.State.Available>(limiter.tryConsume("user:1", limit = 60, window = window, weight = 30))
        assertIs<RateLimiter.State.Exhausted>(limiter.tryConsume("user:1", limit = 60, window = window, weight = 1))

        // After 1 second only 1 token has emitted (no full 60-token reset burst).
        now.addAndGet(1_000L)
        assertIs<RateLimiter.State.Available>(limiter.tryConsume("user:1", limit = 60, window = window, weight = 1))
        assertIs<RateLimiter.State.Exhausted>(limiter.tryConsume("user:1", limit = 60, window = window, weight = 1))
    }

    @Test
    fun `gcra limiter rejects single request exceeding bucket limit`() {
        val limiter = InMemoryGcraLimiter(clockMillis = { 0L })

        val state = limiter.tryConsume("user:1", limit = 10, window = 60.seconds, weight = 11)

        assertIs<RateLimiter.State.Exhausted>(state)
    }

    @Test
    fun `gcra limiter enforces exact atomic weighted capacity under concurrency`() =
        runBlocking {
            val limiter = InMemoryGcraLimiter(clockMillis = { 10_000L })
            val results =
                coroutineScope {
                    (0 until 50)
                        .map {
                            async(Dispatchers.Default) {
                                limiter.tryConsume("user:42", limit = 50, window = 60.seconds, weight = 10)
                            }
                        }.awaitAll()
                }

            assertEquals(5, results.count { it is RateLimiter.State.Available })
            assertEquals(45, results.count { it is RateLimiter.State.Exhausted })
        }

    @Test
    fun `bytesToRateLimitKib rounds up and clamps minimum to one`() {
        assertEquals(1, bytesToRateLimitKib(0L))
        assertEquals(1, bytesToRateLimitKib(1L))
        assertEquals(1, bytesToRateLimitKib(1024L))
        assertEquals(2, bytesToRateLimitKib(1025L))
    }

    @Test
    fun `weighted rate limit preserves bucket detail and headers with StatusPages installed`() =
        testApplication {
            val policy = WeightedRateLimitPolicy(bucket = "telemetry-points-limit", limit = 10, window = 60.seconds)
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    post("/weighted") {
                        if (!consumeWeightedRateLimit(call, policy, weight = 10, requestKey = "user:7")) {
                            return@post
                        }
                        call.respond(HttpStatusCode.Accepted)
                    }
                }
            }

            assertEquals(HttpStatusCode.Accepted, client.post("/weighted").status)
            val rejected = client.post("/weighted")
            val body = rejected.bodyAsText()
            assertEquals(HttpStatusCode.TooManyRequests, rejected.status)
            assertNotNull(rejected.headers[HttpHeaders.RetryAfter])
            assertTrue(rejected.headers["RateLimit"].orEmpty().contains("telemetry-points-limit"))
            assertTrue(rejected.headers["RateLimit-Policy"].orEmpty().contains("telemetry-points-limit"))
            assertTrue(body.contains("telemetry-points-limit"), "StatusPages must not overwrite bucket detail: $body")
        }

    @Test
    fun `gcra limiter handles non-integer emission intervals accurately`() {
        val limiter = InMemoryGcraLimiter(clockMillis = { 10_000L })
        repeat(9) {
            assertIs<RateLimiter.State.Available>(
                limiter.tryConsume("user:9", limit = 9, window = 60.seconds, weight = 1),
            )
        }
        assertIs<RateLimiter.State.Exhausted>(
            limiter.tryConsume("user:9", limit = 9, window = 60.seconds, weight = 1),
        )
    }

    @Test
    fun `gcra limiter bounded eviction preserves active throttled caller debt under sybil key rotation`() {
        val now = AtomicLong(10_000L)
        val limiter = InMemoryGcraLimiter(clockMillis = now::get, maxEntries = 10)
        val window = 60.seconds

        // Exhaust attacker's full 10-token budget so their TAT is far in the future (now + 60s).
        assertIs<RateLimiter.State.Available>(limiter.tryConsume("attacker", limit = 10, window = window, weight = 10))
        assertIs<RateLimiter.State.Exhausted>(limiter.tryConsume("attacker", limit = 10, window = window, weight = 1))

        // Flood with 25 distinct Sybil keys consuming small weights (smaller TAT than attacker).
        repeat(25) { idx ->
            assertIs<RateLimiter.State.Available>(
                limiter.tryConsume("sybil:$idx", limit = 10, window = window, weight = 1),
            )
        }

        // Attacker must STILL be exhausted (debt was not wiped by bounded eviction).
        assertIs<RateLimiter.State.Exhausted>(limiter.tryConsume("attacker", limit = 10, window = window, weight = 1))
    }

    @Test
    fun `loadMigrationDatabaseConfig accepts standalone direct creds and enforces production ssl`() {
        val directOnly =
            mapOf(
                "ENVIRONMENT" to "production",
                "DB_DIRECT_URL" to "jdbc:postgresql://db.example:5432/app?sslmode=verify-full",
                "DB_MIGRATION_USER" to "migrator",
                "DB_MIGRATION_PASSWORD" to UUID.randomUUID().toString(),
            )
        val parsed = loadMigrationDatabaseConfig { key -> directOnly[key].orEmpty() }
        assertEquals("migrator", parsed.migrationUser)

        val missingSsl = directOnly + ("DB_DIRECT_URL" to "jdbc:postgresql://db.example:5432/app")
        assertFailsWith<IllegalArgumentException> {
            loadMigrationDatabaseConfig { key -> missingSsl[key].orEmpty() }
        }

        val unpairedCreds = directOnly - "DB_MIGRATION_PASSWORD"
        assertFailsWith<IllegalArgumentException> {
            loadMigrationDatabaseConfig { key -> unpairedCreds[key].orEmpty() }
        }

        val missingEnv = directOnly - "ENVIRONMENT"
        assertFailsWith<IllegalArgumentException> {
            loadMigrationDatabaseConfig { key -> missingEnv[key].orEmpty() }
        }
    }
}
