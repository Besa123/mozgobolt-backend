/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.routing.dto.response.PROBLEM_JSON_CONTENT_TYPE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.feature.vehicleTracking.routing.dto.request.TelemetryBatchRequestDto
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class AlwaysInvalidRequest(
    val value: String = "",
) : ValidatedRequest {
    override fun validateIssues() =
        listOf(ValidationIssue(pointer = "", code = ValidationCodes.INVALID_VALUE, detail = "always invalid"))
}

@Serializable
private data class AlwaysValidRequest(
    val value: String = "ok",
) : ValidatedRequest {
    override fun validateIssues() = emptyList<ValidationIssue>()
}

class StatusPagesConfigTest {
    @Test
    fun `a request validation failure returns 400 with the validation reasons`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureRequestValidation()
                configureStatusPages()
                routing {
                    post("/validate-test") {
                        call.receive<AlwaysInvalidRequest>()
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val response =
                client.post("/validate-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":"x"}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            val problem = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
            assertEquals("urn:mozgobolt:problem:validation-failed", problem.type)
            assertEquals("Bad Request", problem.title)
            assertEquals(400, problem.status)
            assertEquals("Request validation failed", problem.detail)
            assertEquals("/validate-test", problem.instance)
            assertEquals("VALIDATION_FAILED", problem.code)
            assertEquals(
                listOf(ProblemFieldError(pointer = "", code = "INVALID_VALUE", detail = "always invalid")),
                problem.errors,
            )
        }

    @Test
    fun `a structured validation failure returns RFC 6901 nested pointers`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureRequestValidation()
                configureStatusPages()
                routing {
                    post("/api/v1/vehicle-tracking/telemetry") {
                        call.receive<TelemetryBatchRequestDto>()
                        call.respond(HttpStatusCode.Accepted)
                    }
                }
            }

            val response =
                client.post("/api/v1/vehicle-tracking/telemetry") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"points":[{"latitude":91.0,"longitude":19.04,"recordedAt":"2026-01-01T00:00:00Z"}]}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            val problem = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
            assertEquals("VALIDATION_FAILED", problem.code)
            assertEquals("/api/v1/vehicle-tracking/telemetry", problem.instance)
            assertEquals(1, problem.errors?.size)
            val fieldError = problem.errors?.first()
            assertEquals("/points/0/latitude", fieldError?.pointer)
            assertEquals("OUT_OF_RANGE", fieldError?.code)
        }

    @Test
    fun `a coroutine timeout inside the route returns 504 instead of crashing`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    get("/timeout-test") {
                        withTimeout(1.milliseconds) {
                            delay(500.milliseconds)
                        }
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val response = client.get("/timeout-test")

            assertEquals(HttpStatusCode.GatewayTimeout, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("REQUEST_TIMEOUT", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `a non-timeout cancellation is not converted into the application error envelope`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    get("/cancel-test") {
                        throw CancellationException("request was cancelled")
                    }
                }
            }

            val response = client.get("/cancel-test")

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertFalse(response.bodyAsText().contains("INTERNAL_SERVER_ERROR"))
        }

    @Test
    fun `syntactically invalid json is reported as a malformed request`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    post("/malformed-body-test") {
                        call.receive<AlwaysValidRequest>()
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val response =
                client.post("/malformed-body-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value": this is not valid json""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("MALFORMED_REQUEST", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `a body sent with a content type nothing can convert returns 415 Unsupported Media Type`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    post("/invalid-body-test") {
                        call.receive<AlwaysValidRequest>()
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val response =
                client.post("/invalid-body-test") {
                    contentType(ContentType.Text.Plain)
                    setBody("""{"value":"ok"}""")
                }

            assertEquals(HttpStatusCode.UnsupportedMediaType, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("UNSUPPORTED_MEDIA_TYPE", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals("application/json", response.headers["Accept-Post"])
        }

    @Test
    fun `an unexpected exception returns a generic 500 without leaking internal details`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    get("/boom-test") {
                        error("db password is Str0ngPass1, connection string leaked here")
                    }
                }
            }

            val response = client.get("/boom-test")

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            val body = response.bodyAsText()
            val json = Json.parseToJsonElement(body).jsonObject
            assertFalse("errors" in json)
            val problem = Json.decodeFromString<ProblemDetails>(body)
            assertEquals("urn:mozgobolt:problem:internal-server-error", problem.type)
            assertEquals("Internal Server Error", problem.title)
            assertEquals(500, problem.status)
            assertEquals("An unexpected error occurred", problem.detail)
            assertEquals("/boom-test", problem.instance)
            assertEquals("INTERNAL_SERVER_ERROR", problem.code)
            assertEquals(null, problem.errors)
            assertFalse(body.contains("password"), "the response must not leak the exception message: $body")
            assertFalse(body.contains("Str0ngPass1"), "the response must not leak the exception message: $body")
        }

    @Test
    fun `a 429 status without Retry-After is normalized to problem json with default Retry-After`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    get("/rate-limited-no-header") {
                        call.respond(HttpStatusCode.TooManyRequests)
                    }
                }
            }

            val response = client.get("/rate-limited-no-header")

            assertEquals(HttpStatusCode.TooManyRequests, response.status)
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("60", response.headers["Retry-After"])
            assertEquals("RATE_LIMITED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }
}
