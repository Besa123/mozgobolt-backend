/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.plugin.configureContentNegotiation
import com.mozgobolt.core.routing.dto.response.PROBLEM_JSON_CONTENT_TYPE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.loadtest.forwardedFor
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

class IdempotencyHandlerTest {
    private val defaultTestScope =
        IdempotencyScope(
            principalScope = "anon:${FakeIdempotencyStore().hashAnonPrincipal("ip:localhost")}",
            httpMethod = "POST",
            routeTemplate = "/idempotent-test",
            key = "key-1",
        )

    @Test
    fun `non-cacheable responses cannot schedule post-commit actions`() {
        assertFailsWith<IllegalArgumentException> {
            IdempotentResult(
                statusCode = HttpStatusCode.ServiceUnavailable,
                body = """{"error":"TEMPORARY_FAILURE"}""",
                afterCommitBestEffort = {},
                shouldCacheResponse = false,
            )
        }
    }

    @Test
    fun `request fingerprints are stable with one secret and unlinkable across secrets`() {
        val requestFingerprint = """{"email":"user@example.com","password":"Str0ngPass1"}"""
        val firstSecretFingerprint = keyedFingerprintHash("first-test-secret", requestFingerprint)

        assertEquals(firstSecretFingerprint, keyedFingerprintHash("first-test-secret", requestFingerprint))
        assertNotEquals(firstSecretFingerprint, keyedFingerprintHash("second-test-secret", requestFingerprint))
        assertNotEquals(requestFingerprint, firstSecretFingerprint)
        assertNotEquals(
            FakeIdempotencyStore().hashFingerprint("ip:198.51.100.1"),
            FakeIdempotencyStore().hashAnonPrincipal("ip:198.51.100.1"),
        )
        assertFailsWith<IllegalArgumentException> {
            keyedFingerprintHash("first-test-secret", "")
        }
        assertFailsWith<IllegalArgumentException> {
            keyedFingerprintHash("first-test-secret", " \t")
        }
    }

    @Test
    fun `without an idempotency key header an optional-key handler just runs normally`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations, fingerprintFromHeader = false) }

            val response = client.post("/idempotent-test") {}

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(1, invocations.get())
            assertNull(response.headers["X-Idempotency-Replayed"])
        }

    @Test
    fun `without an idempotency key header a mandatory-key handler returns 400 MISSING_IDEMPOTENCY_KEY`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application {
                installIdempotentTestRoute(
                    store = store,
                    invocations = invocations,
                    shouldRequireKey = true,
                )
            }

            val response = client.post("/idempotent-test") { header("X-Fingerprint", "a") }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("MISSING_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, invocations.get())
        }

    @Test
    fun `present-but-blank idempotency key returns 400 INVALID_IDEMPOTENCY_KEY even when key is optional`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations, shouldRequireKey = false) }

            listOf("", "   ", "\t").forEach { blankValue ->
                val response =
                    client.post("/idempotent-test") {
                        header(IDEMPOTENCY_KEY_HEADER, blankValue)
                        header("X-Fingerprint", "a")
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
                assertEquals(
                    "INVALID_IDEMPOTENCY_KEY",
                    Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                )
            }
            assertNull(validIdempotencyKeyOrNull(listOf("key-1\n")))
            val duplicateHeaderResponse =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "dup-key-1")
                    header(IDEMPOTENCY_KEY_HEADER, "dup-key-2")
                    header("X-Fingerprint", "a")
                }
            assertEquals(HttpStatusCode.BadRequest, duplicateHeaderResponse.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, duplicateHeaderResponse.contentType())
            assertEquals(
                "INVALID_IDEMPOTENCY_KEY",
                Json.decodeFromString<ProblemDetails>(duplicateHeaderResponse.bodyAsText()).code,
            )
            assertEquals(0, invocations.get())
        }

    @Test
    fun `prepared route rejects missing key with MISSING_IDEMPOTENCY_KEY and blank key with INVALID_IDEMPOTENCY_KEY`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val prepareCalls = AtomicInteger()
            val handlerCalls = AtomicInteger()
            application {
                configureContentNegotiation()
                routing {
                    post("/prepared-required-test") {
                        idempotentPrepared(
                            store = store,
                            requestFingerprint = "request",
                            prepare = { prepareCalls.incrementAndGet() },
                            shouldRequireKey = true,
                        ) { prepared ->
                            handlerCalls.incrementAndGet()
                            idempotentResult(HttpStatusCode.Created, mapOf("prepared" to prepared))
                        }
                    }
                }
            }

            val missing = client.post("/prepared-required-test") {}
            val blank =
                client.post("/prepared-required-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "   ")
                }

            assertEquals(HttpStatusCode.BadRequest, missing.status)
            assertEquals("MISSING_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(missing.bodyAsText()).code)
            assertEquals(HttpStatusCode.BadRequest, blank.status)
            assertEquals("INVALID_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(blank.bodyAsText()).code)
            assertEquals(0, prepareCalls.get())
            assertEquals(0, handlerCalls.get())
        }

    @Test
    fun `a fresh idempotency key runs the handler once and stores the result`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations) }

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(1, invocations.get())
            assertEquals(201, store.find(defaultTestScope)?.statusCode)
        }

    @Test
    fun `replaying the same key and fingerprint returns stored response and headers without re-running handler`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application {
                installIdempotentTestRoute(
                    store = store,
                    invocations = invocations,
                    responseHeaders = mapOf(HttpHeaders.Location to "/api/v1/items/42"),
                )
            }

            val first =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }
            val replay =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.Created, first.status)
            assertEquals("/api/v1/items/42", first.headers[HttpHeaders.Location])
            assertEquals(HttpStatusCode.Created, replay.status)
            assertEquals(1, invocations.get(), "handler must not run a second time on replay")
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals("/api/v1/items/42", replay.headers[HttpHeaders.Location])
            assertEquals("""{"call":1}""", replay.bodyAsText())
        }

    @Test
    fun `empty-body 202 response and replay omit Content-Type application json`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application {
                configureContentNegotiation()
                routing {
                    post("/empty-accepted") {
                        idempotent(store, requestFingerprint = "empty-accepted") {
                            invocations.incrementAndGet()
                            IdempotentResult(
                                statusCode = HttpStatusCode.Accepted,
                                body = "",
                            )
                        }
                    }
                }
            }
            val key = UUID.randomUUID().toString()

            val first = client.post("/empty-accepted") { header(IDEMPOTENCY_KEY_HEADER, key) }
            val replay = client.post("/empty-accepted") { header(IDEMPOTENCY_KEY_HEADER, key) }

            assertEquals(HttpStatusCode.Accepted, first.status)
            assertEquals("", first.bodyAsText())
            assertFalse(first.headers[HttpHeaders.ContentType]?.contains("application/json") == true)

            assertEquals(HttpStatusCode.Accepted, replay.status)
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals("", replay.bodyAsText())
            assertFalse(replay.headers[HttpHeaders.ContentType]?.contains("application/json") == true)
            assertEquals(1, invocations.get())
        }

    @Test
    fun `same idempotency key is isolated across routes and HTTP methods`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val postACount = AtomicInteger(0)
            val postBCount = AtomicInteger(0)
            val putACount = AtomicInteger(0)
            application {
                configureContentNegotiation()
                routing {
                    post("/items/{id}/action-a") {
                        idempotent(store, requestFingerprint = "a:${call.parameters["id"]}") {
                            idempotentResult(HttpStatusCode.OK, mapOf("a" to postACount.incrementAndGet()))
                        }
                    }
                    post("/items/{id}/action-b") {
                        idempotent(store, requestFingerprint = "b:${call.parameters["id"]}") {
                            idempotentResult(HttpStatusCode.OK, mapOf("b" to postBCount.incrementAndGet()))
                        }
                    }
                    put("/items/{id}/action-a") {
                        idempotent(store, requestFingerprint = "put:${call.parameters["id"]}") {
                            idempotentResult(HttpStatusCode.OK, mapOf("put" to putACount.incrementAndGet()))
                        }
                    }
                }
            }
            val sharedKey = UUID.randomUUID().toString()

            val resPostA = client.post("/items/1/action-a") { header(IDEMPOTENCY_KEY_HEADER, sharedKey) }
            val resPostB = client.post("/items/1/action-b") { header(IDEMPOTENCY_KEY_HEADER, sharedKey) }
            val resPutA = client.put("/items/1/action-a") { header(IDEMPOTENCY_KEY_HEADER, sharedKey) }

            assertEquals(HttpStatusCode.OK, resPostA.status)
            assertEquals(HttpStatusCode.OK, resPostB.status)
            assertEquals(HttpStatusCode.OK, resPutA.status)
            assertNull(resPostB.headers["X-Idempotency-Replayed"])
            assertNull(resPutA.headers["X-Idempotency-Replayed"])
            assertEquals(1, postACount.get())
            assertEquals(1, postBCount.get())
            assertEquals(1, putACount.get())
        }

    @Test
    fun `same idempotency key on same route is isolated across principals`() =
        testApplication {
            configureTestEnvironment()
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    protectedApi {
                        post("/scoped-principal-test") {
                            idempotent(store, requestFingerprint = "same-payload") {
                                idempotentResult(HttpStatusCode.Created, mapOf("call" to invocations.incrementAndGet()))
                            }
                        }
                    }
                }
            }
            val sharedKey = UUID.randomUUID().toString()
            val user1Token = testAccessTokenFor(userId = 1, role = "BUYER")
            val user2Token = testAccessTokenFor(userId = 2, role = "BUYER")

            val firstUser =
                client.post("/scoped-principal-test") {
                    bearerAuth(user1Token)
                    header(IDEMPOTENCY_KEY_HEADER, sharedKey)
                }
            val secondUser =
                client.post("/scoped-principal-test") {
                    bearerAuth(user2Token)
                    header(IDEMPOTENCY_KEY_HEADER, sharedKey)
                }

            assertEquals(HttpStatusCode.Created, firstUser.status)
            assertEquals(HttpStatusCode.Created, secondUser.status)
            assertNull(secondUser.headers["X-Idempotency-Replayed"])
            assertEquals(2, invocations.get())
        }

    @Test
    fun `best-effort post-commit action runs once and is not repeated on replay`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            val afterCommitInvocations = AtomicInteger(0)
            application {
                installIdempotentTestRoute(
                    store = store,
                    invocations = invocations,
                    afterCommitBestEffort = { afterCommitInvocations.incrementAndGet() },
                )
            }

            repeat(2) {
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }
            }

            assertEquals(1, invocations.get())
            assertEquals(1, afterCommitInvocations.get())
        }

    @Test
    fun `prepared work is skipped for an already completed idempotency key`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val prepareCalls = AtomicInteger()
            val handlerCalls = AtomicInteger()
            application {
                configureContentNegotiation()
                routing {
                    post("/prepared-idempotent-test") {
                        idempotentPrepared(
                            store = store,
                            requestFingerprint = "request",
                            prepare = { prepareCalls.incrementAndGet() },
                        ) { prepared ->
                            handlerCalls.incrementAndGet()
                            idempotentResult(HttpStatusCode.Created, mapOf("prepared" to prepared))
                        }
                    }
                }
            }

            val first =
                client.post("/prepared-idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "prepared-key")
                }
            val replay =
                client.post("/prepared-idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "prepared-key")
                }

            assertEquals(HttpStatusCode.Created, first.status)
            assertEquals(HttpStatusCode.Created, replay.status)
            assertEquals(1, prepareCalls.get())
            assertEquals(1, handlerCalls.get())
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
        }

    @Test
    fun `reusing the same key with a different payload fingerprint is rejected`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations) }

            client.post("/idempotent-test") {
                header(IDEMPOTENCY_KEY_HEADER, "key-1")
                header("X-Fingerprint", "a")
            }
            val conflicting =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "b")
                }

            assertEquals(HttpStatusCode.UnprocessableEntity, conflicting.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, conflicting.contentType())
            val problem = Json.decodeFromString<ProblemDetails>(conflicting.bodyAsText())
            assertEquals("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD", problem.code)
            assertEquals(422, problem.status)
            assertEquals("/idempotent-test", problem.instance)
            assertEquals(1, invocations.get(), "handler must not run for a rejected key reuse")
        }

    @Test
    fun `cached idempotentProblem response preserves application problem+json content type on replay`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application {
                configureContentNegotiation()
                routing {
                    post("/idempotent-problem-test") {
                        idempotent(store, requestFingerprint = "conflict-payload") {
                            invocations.incrementAndGet()
                            idempotentProblem(
                                statusCode = HttpStatusCode.Conflict,
                                code = "ALREADY_EXISTS",
                                detail = "Account already exists",
                            )
                        }
                    }
                }
            }
            val key = UUID.randomUUID().toString()

            val first = client.post("/idempotent-problem-test") { header(IDEMPOTENCY_KEY_HEADER, key) }
            val replay = client.post("/idempotent-problem-test") { header(IDEMPOTENCY_KEY_HEADER, key) }

            assertEquals(HttpStatusCode.Conflict, first.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, first.contentType())
            assertEquals(HttpStatusCode.Conflict, replay.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, replay.contentType())
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals(1, replay.headers.getAll(HttpHeaders.ContentType)?.size)
            val replayedProblem = Json.decodeFromString<ProblemDetails>(replay.bodyAsText())
            assertEquals("ALREADY_EXISTS", replayedProblem.code)
            assertEquals("Account already exists", replayedProblem.detail)
            assertEquals("/idempotent-problem-test", replayedProblem.instance)
            assertEquals(1, invocations.get())
        }

    @Test
    fun `malformed stored Content-Type header on replay falls back safely to JSON instead of 500`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            val now = Instant.now()
            store.seed(
                IdempotencyRecord(
                    scope = defaultTestScope,
                    requestHash = store.hashFingerprint("a"),
                    status = IdempotencyStatus.COMPLETED,
                    statusCode = HttpStatusCode.Created.value,
                    responseBody = """{"call":1}""",
                    responseHeaders = mapOf(HttpHeaders.ContentType to "not-a-valid-content-type"),
                    createdAt = now,
                    expiresAt = now.plus(24.hours.toJavaDuration()),
                ),
            )
            application { installIdempotentTestRoute(store, invocations) }

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(ContentType.Application.Json.withCharset(Charsets.UTF_8), response.contentType())
            assertEquals("""{"call":1}""", response.bodyAsText())
            assertEquals("true", response.headers["X-Idempotency-Replayed"])
            assertEquals(0, invocations.get())
        }

    @Test
    fun `a legacy completed key without a fingerprint is not replayed`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            val now = Instant.now()
            store.seed(
                IdempotencyRecord(
                    scope = defaultTestScope,
                    requestHash = "",
                    status = IdempotencyStatus.COMPLETED,
                    statusCode = HttpStatusCode.Created.value,
                    responseBody = """{"call":0}""",
                    createdAt = now,
                    expiresAt = now.plus(24.hours.toJavaDuration()),
                ),
            )
            application { installIdempotentTestRoute(store, invocations) }

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            assertEquals(0, invocations.get())
            assertEquals(HttpStatusCode.Created.value, store.find(defaultTestScope)?.statusCode)
        }

    @Test
    fun `a key that is still locked and not stale is rejected as in-progress with Retry-After`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations) }
            store.seed(inProgressRecord(store, fingerprint = "a", createdAt = Instant.now()))

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("1", response.headers[HttpHeaders.RetryAfter])
            assertEquals("REQUEST_IN_PROGRESS", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, invocations.get())
        }

    @Test
    fun `a stale lock left behind by a crashed request is cleared and retried`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations) }
            store.seed(inProgressRecord(store, fingerprint = "a", createdAt = Instant.now().minusSeconds(600)))

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(1, invocations.get(), "a stale lock should let the handler run")
        }

    @Test
    fun `losing the race to acquire the lock is rejected as in-progress with Retry-After, not run twice`() =
        testApplication {
            val invocations = AtomicInteger(0)
            val raceLosingStore =
                object : IdempotencyStore by FakeIdempotencyStore() {
                    override suspend fun execute(
                        scope: IdempotencyScope,
                        fingerprint: String,
                        handler: suspend () -> IdempotentResult,
                    ) = IdempotencyExecution.Rejected(
                        statusCode = HttpStatusCode.Conflict.value,
                        error = REQUEST_IN_PROGRESS,
                        retryAfterSeconds = IN_PROGRESS_RETRY_AFTER_SECONDS,
                    )
                }
            application { installIdempotentTestRoute(raceLosingStore, invocations) }

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("1", response.headers[HttpHeaders.RetryAfter])
            assertEquals("REQUEST_IN_PROGRESS", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, invocations.get(), "the handler must not run if the lock could not be acquired")
        }

    @Test
    fun `an idempotency key with invalid characters is rejected before the handler runs`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations) }

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "not a valid key!!")
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, invocations.get())
        }

    @Test
    fun `an idempotency key over the maximum length is rejected before the handler runs`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations) }

            val response =
                client.post("/idempotent-test") {
                    header(IDEMPOTENCY_KEY_HEADER, "a".repeat(65))
                    header("X-Fingerprint", "a")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, invocations.get())
        }

    @Test
    fun `an empty request fingerprint is rejected before the handler runs`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application { installIdempotentTestRoute(store, invocations, fingerprintFromHeader = false) }

            val response = client.post("/idempotent-test") { header(IDEMPOTENCY_KEY_HEADER, "key-1") }

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals(0, invocations.get())
            assertNull(store.find(defaultTestScope))
        }

    @Test
    fun `two distinct anonymous client IPs using the same idempotency key do not collide`() =
        testApplication {
            configureTestEnvironment()
            val store = FakeIdempotencyStore()
            val invocations = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    post("/anon-ip-isolation") {
                        idempotent(store, requestFingerprint = "same-payload") {
                            idempotentResult(HttpStatusCode.Created, mapOf("call" to invocations.incrementAndGet()))
                        }
                    }
                }
            }
            val sharedKey = UUID.randomUUID().toString()

            val firstIp =
                client.post("/anon-ip-isolation") {
                    header(IDEMPOTENCY_KEY_HEADER, sharedKey)
                    header("X-Forwarded-For", forwardedFor("198.51.100.10"))
                }
            val secondIp =
                client.post("/anon-ip-isolation") {
                    header(IDEMPOTENCY_KEY_HEADER, sharedKey)
                    header("X-Forwarded-For", forwardedFor("198.51.100.11"))
                }

            assertEquals(HttpStatusCode.Created, firstIp.status)
            assertEquals(HttpStatusCode.Created, secondIp.status)
            assertNull(secondIp.headers["X-Idempotency-Replayed"])
            assertEquals(2, invocations.get())
        }

    @Test
    fun `concurrent idempotentPrepared requests run prepare once and reject concurrent caller with 409`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val prepareCalls = AtomicInteger(0)
            val handlerCalls = AtomicInteger(0)
            val prepareStarted = CompletableDeferred<Unit>()
            val releasePrepare = CompletableDeferred<Unit>()
            application {
                configureContentNegotiation()
                routing {
                    post("/prepared-concurrent") {
                        idempotentPrepared(
                            store = store,
                            requestFingerprint = "same-request",
                            prepare = {
                                val count = prepareCalls.incrementAndGet()
                                prepareStarted.complete(Unit)
                                withTimeout(5_000) { releasePrepare.await() }
                                count
                            },
                        ) { prepared ->
                            handlerCalls.incrementAndGet()
                            idempotentResult(HttpStatusCode.Created, mapOf("prepared" to prepared))
                        }
                    }
                }
            }
            val key = UUID.randomUUID().toString()

            coroutineScope {
                val first =
                    async(Dispatchers.Default) {
                        client.post("/prepared-concurrent") {
                            header(IDEMPOTENCY_KEY_HEADER, key)
                        }
                    }
                withTimeout(5_000) { prepareStarted.await() }

                val second =
                    client.post("/prepared-concurrent") {
                        header(IDEMPOTENCY_KEY_HEADER, key)
                    }

                assertEquals(HttpStatusCode.Conflict, second.status)
                assertEquals("1", second.headers[HttpHeaders.RetryAfter])
                assertEquals(
                    "REQUEST_IN_PROGRESS",
                    Json.decodeFromString<ProblemDetails>(second.bodyAsText()).code,
                )

                releasePrepare.complete(Unit)
                val firstResponse = first.await()
                assertEquals(HttpStatusCode.Created, firstResponse.status)
                assertEquals(1, prepareCalls.get())
                assertEquals(1, handlerCalls.get())
            }
        }

    @Test
    fun `failed or cancelled prepare releases pending claim so subsequent retry succeeds`() =
        testApplication {
            val store = FakeIdempotencyStore()
            val prepareCalls = AtomicInteger(0)
            val handlerCalls = AtomicInteger(0)
            var failureToThrow: Throwable? = CancellationException("caller disconnected")
            application {
                configureContentNegotiation()
                routing {
                    post("/prepared-cleanup") {
                        idempotentPrepared(
                            store = store,
                            requestFingerprint = "same-request",
                            prepare = {
                                prepareCalls.incrementAndGet()
                                failureToThrow?.let { throw it }
                                "ok"
                            },
                        ) { prepared ->
                            handlerCalls.incrementAndGet()
                            idempotentResult(HttpStatusCode.Created, mapOf("prepared" to prepared))
                        }
                    }
                }
            }
            val key = UUID.randomUUID().toString()

            val cancelledResponse = client.post("/prepared-cleanup") { header(IDEMPOTENCY_KEY_HEADER, key) }
            assertEquals(HttpStatusCode.InternalServerError, cancelledResponse.status)
            failureToThrow = IllegalStateException("transient failure")
            val exceptionResponse = client.post("/prepared-cleanup") { header(IDEMPOTENCY_KEY_HEADER, key) }
            assertEquals(HttpStatusCode.InternalServerError, exceptionResponse.status)

            failureToThrow = null
            val retryResponse = client.post("/prepared-cleanup") { header(IDEMPOTENCY_KEY_HEADER, key) }
            assertEquals(HttpStatusCode.Created, retryResponse.status)
            assertEquals(3, prepareCalls.get())
            assertEquals(1, handlerCalls.get())
        }

    private fun inProgressRecord(
        store: IdempotencyStore,
        fingerprint: String,
        createdAt: Instant,
    ) = IdempotencyRecord(
        scope = defaultTestScope,
        requestHash = store.hashFingerprint(fingerprint),
        status = IdempotencyStatus.PENDING,
        statusCode = 0,
        responseBody = "",
        createdAt = createdAt,
        expiresAt = createdAt.plusSeconds(IDEMPOTENCY_LOCK_TIMEOUT_SECONDS),
    )

    private fun Application.installIdempotentTestRoute(
        store: IdempotencyStore,
        invocations: AtomicInteger,
        fingerprintFromHeader: Boolean = true,
        shouldRequireKey: Boolean = false,
        responseHeaders: Map<String, String> = emptyMap(),
        afterCommitBestEffort: (suspend () -> Unit)? = null,
    ) {
        configureContentNegotiation()
        routing {
            post("/idempotent-test") {
                val fingerprint = if (fingerprintFromHeader) call.request.headers["X-Fingerprint"] ?: "" else ""
                idempotent(
                    store = store,
                    requestFingerprint = fingerprint,
                    shouldRequireKey = shouldRequireKey,
                ) {
                    idempotentResult(
                        statusCode = HttpStatusCode.Created,
                        body = mapOf("call" to invocations.incrementAndGet()),
                        afterCommitBestEffort = afterCommitBestEffort,
                        responseHeaders = responseHeaders,
                    )
                }
            }
        }
    }
}
