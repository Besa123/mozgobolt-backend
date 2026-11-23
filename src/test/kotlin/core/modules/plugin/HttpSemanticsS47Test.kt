/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.ratelimit.RateLimitStoreUnavailableException
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testAccessTokenSessionValidator
import com.mozgobolt.core.utility.functions.DEVICE_ID_HEADER
import com.mozgobolt.core.utility.functions.DeviceIdHeaderResult
import com.mozgobolt.core.utility.functions.parseDeviceIdValue
import com.mozgobolt.core.utility.functions.publicRateLimitedApi
import com.mozgobolt.feature.sync.data.DisabledPubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.sync.routing.syncRoutes
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Serializable
private data class StrictPatchPayload(
    val name: String,
)

class HttpSemanticsS47Test {
    @Test
    fun `405 Method Not Allowed includes Allow header with HEAD when GET exists and 404 returns ProblemDetails`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        get("/items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                        post("/items") { call.respond(HttpStatusCode.Created, mapOf("ok" to true)) }
                    }
                }
            }

            val methodNotAllowed = client.delete("/api/v1/items")
            assertEquals(HttpStatusCode.MethodNotAllowed, methodNotAllowed.status)
            assertEquals("GET, HEAD, POST", methodNotAllowed.headers[HttpHeaders.Allow])
            assertTrue(methodNotAllowed.bodyAsText().contains("METHOD_NOT_ALLOWED"))

            val notFound = client.get("/api/v1/does-not-exist")
            assertEquals(HttpStatusCode.NotFound, notFound.status)
            assertTrue(notFound.contentType()?.match(ContentType.Application.ProblemJson) == true)
            assertTrue(notFound.bodyAsText().contains("NOT_FOUND"))
        }

    @Test
    fun `415 Unsupported Media Type returns Accept-Post and Accept-Patch and 406 returns ProblemDetails`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        post("/items") {
                            call.receive<StrictPatchPayload>()
                            call.respond(HttpStatusCode.OK)
                        }
                        post("/items/1/picture") {
                            call.receive<StrictPatchPayload>()
                            call.respond(HttpStatusCode.OK)
                        }
                        patch("/items/1") {
                            call.receive<StrictPatchPayload>()
                            call.respond(HttpStatusCode.OK)
                        }
                        get("/items") { call.respond(HttpStatusCode.OK, StrictPatchPayload("demo")) }
                    }
                }
            }

            val postUnsupported =
                client.post("/api/v1/items") {
                    contentType(ContentType.Text.Plain)
                    setBody("hello")
                }
            assertEquals(HttpStatusCode.UnsupportedMediaType, postUnsupported.status)
            assertEquals("application/json", postUnsupported.headers["Accept-Post"])

            val pictureUnsupported =
                client.post("/api/v1/items/1/picture") {
                    contentType(ContentType.Text.Plain)
                    setBody("hello")
                }
            assertEquals(HttpStatusCode.UnsupportedMediaType, pictureUnsupported.status)
            assertEquals("multipart/form-data", pictureUnsupported.headers["Accept-Post"])

            val patchUnsupported =
                client.patch("/api/v1/items/1") {
                    contentType(ContentType.Text.Plain)
                    setBody("hello")
                }
            assertEquals(HttpStatusCode.UnsupportedMediaType, patchUnsupported.status)
            assertEquals("application/json, application/merge-patch+json", patchUnsupported.headers["Accept-Patch"])

            val notAcceptable =
                client.get("/api/v1/items") {
                    header(HttpHeaders.Accept, "application/xml")
                }
            assertEquals(HttpStatusCode.NotAcceptable, notAcceptable.status)
            assertTrue(notAcceptable.bodyAsText().contains("NOT_ACCEPTABLE"))
        }

    @Test
    fun `merge-patch+json is accepted on PATCH and unknown JSON properties are rejected with 400`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        patch("/items/1") {
                            val payload = call.receive<StrictPatchPayload>()
                            call.respond(HttpStatusCode.OK, payload)
                        }
                    }
                }
            }

            val mergePatchOk =
                client.patch("/api/v1/items/1") {
                    contentType(ContentType("application", "merge-patch+json"))
                    setBody("""{"name":"updated"}""")
                }
            assertEquals(HttpStatusCode.OK, mergePatchOk.status)

            val unknownKeyRejected =
                client.patch("/api/v1/items/1") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"updated","extra":123}""")
                }
            assertEquals(HttpStatusCode.BadRequest, unknownKeyRejected.status)
        }

    @Test
    fun `Early-Data 1 is rejected with 425 on unsafe methods and allowed on GET`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        get("/items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                        post("/items") { call.respond(HttpStatusCode.Created, mapOf("ok" to true)) }
                    }
                }
            }

            val getResponse =
                client.get("/api/v1/items") {
                    header("Early-Data", "1")
                }
            assertEquals(HttpStatusCode.OK, getResponse.status)

            val postResponse =
                client.post("/api/v1/items") {
                    header("Early-Data", "0, 1")
                }
            assertEquals(HttpStatusCode.TooEarly, postResponse.status)
            assertNotNull(postResponse.headers[HttpHeaders.XRequestId])
            assertTrue(postResponse.bodyAsText().contains("TOO_EARLY"))
        }

    @Test
    fun `domain 404 ProblemDetails is preserved without being overwritten by generic NOT_FOUND`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        get("/vehicles/missing") {
                            call.respondProblem(
                                status = HttpStatusCode.NotFound,
                                code = "VEHICLE_NOT_FOUND",
                                detail = "Vehicle does not exist",
                            )
                        }
                    }
                }
            }

            val response = client.get("/api/v1/vehicles/missing")
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertTrue(response.bodyAsText().contains("VEHICLE_NOT_FOUND"))
        }

    @Test
    fun `IETF RateLimit headers follow RFC 9651 on 200 and 429 and 503 sets Retry-After 5`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        get("/items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                        publicRateLimitedApi(AUTH_LIMIT) {
                            get("/limited") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                        }
                        get("/unavailable") { throw RateLimitStoreUnavailableException() }
                    }
                }
            }

            val okResponse = client.get("/api/v1/items")
            assertEquals(HttpStatusCode.OK, okResponse.status)
            val rateLimit = assertNotNull(okResponse.headers["RateLimit"])
            val rateLimitPolicy = assertNotNull(okResponse.headers["RateLimit-Policy"])
            assertTrue(rateLimit.startsWith("\"global\";r="))
            assertTrue(rateLimit.contains(";t="))
            assertEquals("\"global\";q=150;w=60", rateLimitPolicy)

            repeat(5) {
                assertEquals(HttpStatusCode.OK, client.get("/api/v1/limited").status)
            }
            val exhausted = client.get("/api/v1/limited")
            assertEquals(HttpStatusCode.TooManyRequests, exhausted.status)
            assertNotNull(exhausted.headers[HttpHeaders.RetryAfter])
            assertTrue(assertNotNull(exhausted.headers["RateLimit"]).startsWith("\"auth-limit\";r=0;t="))
            assertEquals("\"auth-limit\";q=5;w=60", exhausted.headers["RateLimit-Policy"])

            val unavailable = client.get("/api/v1/unavailable")
            assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
            assertEquals("5", unavailable.headers[HttpHeaders.RetryAfter])
        }

    @Test
    fun `sync live rejects over-length or control-char X-Device-Id with 400 INVALID_DEVICE_ID`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        syncRoutes(
                            syncService = FakeSyncService(),
                            syncEventHub = StubSyncEventHub(),
                            accessTokenSessionValidator = testAccessTokenSessionValidator(),
                            pubNubSyncService = DisabledPubNubSyncService(),
                        )
                    }
                }
            }

            val token = testAccessTokenFor(userId = 1L, role = "BUYER")

            val unauthenticated =
                client.get("/api/v1/sync/live") {
                    header(DEVICE_ID_HEADER, "a".repeat(301))
                }
            assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)

            val overLength =
                client.get("/api/v1/sync/live") {
                    bearerAuth(token)
                    header(DEVICE_ID_HEADER, "a".repeat(301))
                }
            assertEquals(HttpStatusCode.BadRequest, overLength.status)
            assertTrue(overLength.bodyAsText().contains("INVALID_DEVICE_ID"))

            assertEquals(DeviceIdHeaderResult.Invalid, parseDeviceIdValue("dev\u0007ice"))
            assertEquals(DeviceIdHeaderResult.Invalid, parseDeviceIdValue("dev\u0000ice"))
            assertEquals(DeviceIdHeaderResult.Invalid, parseDeviceIdValue("\u001Fdevice-1\u001F"))
            assertEquals(DeviceIdHeaderResult.Invalid, parseDeviceIdValue("a".repeat(301)))
            assertEquals(DeviceIdHeaderResult.Valid("device-1"), parseDeviceIdValue("  device-1  "))
        }
}

private class StubSyncEventHub : SyncEventHub {
    override fun subscribe(userId: Long): Flow<SyncHint> = emptyFlow()

    override fun publish(
        userId: Long,
        eventId: Long,
        originDeviceId: String?,
    ) = Unit
}
