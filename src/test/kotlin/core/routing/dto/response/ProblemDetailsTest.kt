/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing.dto.response

import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.idempotency.IDEMPOTENCY_KEY_HEADER
import com.mozgobolt.core.data.idempotency.idempotent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ProblemDetailsTest {
    @Test
    fun `problemDetails factory normalizes type URN and omits blank or empty optional fields`() {
        val minimal =
            problemDetails(
                status = HttpStatusCode.Forbidden,
                code = "EMAIL_NOT_VERIFIED",
                detail = "   ",
                instance = "",
                errors = emptyList(),
            )

        assertEquals("urn:mozgobolt:problem:email-not-verified", minimal.type)
        assertEquals("Forbidden", minimal.title)
        assertEquals(403, minimal.status)
        assertNull(minimal.detail)
        assertNull(minimal.instance)
        assertEquals("EMAIL_NOT_VERIFIED", minimal.code)
        assertNull(minimal.errors)

        val encoded = ProblemJson.encodeToString(minimal)
        val jsonObject = Json.parseToJsonElement(encoded).jsonObject
        assertFalse("detail" in jsonObject)
        assertFalse("instance" in jsonObject)
        assertFalse("errors" in jsonObject)
    }

    @Test
    fun `respondProblem emits RFC 9457 payload with application problem+json content type`() =
        testApplication {
            application {
                routing {
                    get("/api/v1/vehicles/42") {
                        call.respondProblem(
                            status = HttpStatusCode.UnprocessableEntity,
                            code = "VALIDATION_FAILED",
                            detail = "Request validation failed",
                            errors =
                                listOf(
                                    ProblemFieldError(
                                        pointer = "/points/0/latitude",
                                        code = "OUT_OF_RANGE",
                                        detail = "Point 0: latitude must be between -90.0 and 90.0",
                                    ),
                                ),
                        )
                    }
                }
            }

            val response = client.get("/api/v1/vehicles/42")

            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals(PROBLEM_JSON_HEADER_VALUE, response.headers[HttpHeaders.ContentType])

            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("urn:mozgobolt:problem:validation-failed", json["type"]?.jsonPrimitive?.content)
            assertEquals(422, json["status"]?.jsonPrimitive?.int)
            assertEquals("Request validation failed", json["detail"]?.jsonPrimitive?.content)
            assertEquals("/api/v1/vehicles/42", json["instance"]?.jsonPrimitive?.content)
            assertEquals("VALIDATION_FAILED", json["code"]?.jsonPrimitive?.content)
            val errors = json["errors"]?.jsonArray
            assertEquals(1, errors?.size)
            val firstError = errors?.first()?.jsonObject
            assertEquals("/points/0/latitude", firstError?.get("pointer")?.jsonPrimitive?.content)
            assertEquals("OUT_OF_RANGE", firstError?.get("code")?.jsonPrimitive?.content)
        }

    @Test
    fun `respondInternalServerErrorProblem emits the locked 500 shape without errors`() =
        testApplication {
            application {
                routing {
                    get("/api/v1/boom") {
                        call.respondInternalServerErrorProblem()
                    }
                }
            }

            val response = client.get("/api/v1/boom")

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("urn:mozgobolt:problem:internal-server-error", json["type"]?.jsonPrimitive?.content)
            assertEquals("Internal Server Error", json["title"]?.jsonPrimitive?.content)
            assertEquals(500, json["status"]?.jsonPrimitive?.int)
            assertEquals("An unexpected error occurred", json["detail"]?.jsonPrimitive?.content)
            assertEquals("/api/v1/boom", json["instance"]?.jsonPrimitive?.content)
            assertEquals("INTERNAL_SERVER_ERROR", json["code"]?.jsonPrimitive?.content)
            assertFalse("errors" in json)
        }

    @Test
    fun `idempotentProblem returns problem+json header and replays identically`() =
        testApplication {
            val store = FakeIdempotencyStore()
            application {
                routing {
                    post("/api/v1/companies") {
                        idempotent(store, requestFingerprint = "dup-company") {
                            idempotentProblem(
                                statusCode = HttpStatusCode.Conflict,
                                code = "ALREADY_MEMBER",
                                detail = "User already belongs to a company",
                            )
                        }
                    }
                }
            }
            val key = UUID.randomUUID().toString()

            val first = client.post("/api/v1/companies") { header(IDEMPOTENCY_KEY_HEADER, key) }
            val replay = client.post("/api/v1/companies") { header(IDEMPOTENCY_KEY_HEADER, key) }

            assertEquals(HttpStatusCode.Conflict, first.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, first.contentType())
            assertEquals(HttpStatusCode.Conflict, replay.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, replay.contentType())
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            val decoded = Json.decodeFromString<ProblemDetails>(replay.bodyAsText())
            assertEquals("urn:mozgobolt:problem:already-member", decoded.type)
            assertEquals("ALREADY_MEMBER", decoded.code)
            assertEquals("/api/v1/companies", decoded.instance)
        }

    @Test
    fun `respondProblem strips query parameters from instance path`() =
        testApplication {
            application {
                routing {
                    get("/api/v1/vehicles/42") {
                        call.respondProblem(
                            status = HttpStatusCode.NotFound,
                            code = "VEHICLE_NOT_FOUND",
                        )
                    }
                }
            }

            val response = client.get("/api/v1/vehicles/42?cursor=abc123&lat=47.5")

            assertEquals(HttpStatusCode.NotFound, response.status)
            val decoded = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
            assertEquals("/api/v1/vehicles/42", decoded.instance)
        }

    @Test
    fun `idempotentProblem overrides case-insensitive content-type header with problem+json`() =
        testApplication {
            val store = FakeIdempotencyStore()
            application {
                routing {
                    post("/api/v1/companies") {
                        idempotent(store, requestFingerprint = "case-ct") {
                            idempotentProblem(
                                statusCode = HttpStatusCode.Conflict,
                                code = "ALREADY_MEMBER",
                                responseHeaders = mapOf("content-type" to "text/plain"),
                            )
                        }
                    }
                }
            }
            val key = UUID.randomUUID().toString()

            val response = client.post("/api/v1/companies") { header(IDEMPOTENCY_KEY_HEADER, key) }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals(1, response.headers.getAll(HttpHeaders.ContentType)?.size)
        }
}
