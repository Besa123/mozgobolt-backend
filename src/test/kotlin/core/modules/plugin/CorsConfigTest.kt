/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.IDEMPOTENCY_KEY_HEADER
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.utility.functions.DEVICE_ID_HEADER
import com.mozgobolt.feature.user.routing.SESSION_TRANSPORT_HEADER
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.ktor.server.routing.post as routePost

class CorsConfigTest {
    @Test
    fun `an allowed origin gets Access-Control-Allow-Origin and credentials on a simple request`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val response = client.get("/cors-test") { header(HttpHeaders.Origin, "https://allowed.example.com") }

            assertEquals("https://allowed.example.com", response.headers[HttpHeaders.AccessControlAllowOrigin])
            assertEquals("true", response.headers[HttpHeaders.AccessControlAllowCredentials])
        }

    @Test
    fun `a disallowed origin does not get an Access-Control-Allow-Origin header`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val response = client.get("/cors-test") { header(HttpHeaders.Origin, "https://evil.example.com") }

            assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
        }

    @Test
    fun `a disallowed origin preflight request is rejected`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val response =
                client.options("/cors-test") {
                    header(HttpHeaders.Origin, "https://evil.example.com")
                    header(HttpHeaders.AccessControlRequestMethod, HttpMethod.Get.value)
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
        }

    @Test
    fun `localhost dev origins are allowed outside production even when not configured`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "",
                        "ktor.environment" to "local",
                    )
            }
            application { installCorsTestRoute() }

            val response = client.get("/cors-test") { header(HttpHeaders.Origin, "http://localhost:3000") }

            assertEquals("http://localhost:3000", response.headers[HttpHeaders.AccessControlAllowOrigin])
        }

    @Test
    fun `localhost dev origins are not allowed in production, staging, or unknown environments`() {
        listOf("production", "staging", "prodction").forEach { env ->
            testApplication {
                environment {
                    config =
                        MapApplicationConfig(
                            "app.cors.allowedHosts" to "",
                            "ktor.environment" to env,
                        )
                }
                application { installCorsTestRoute() }

                val response = client.get("/cors-test") { header(HttpHeaders.Origin, "http://localhost:3000") }

                assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
            }
        }
    }

    @Test
    fun `a preflight requesting idempotency-key and device-id headers from an allowed origin is not rejected`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val requestedHeaders =
                listOf(
                    HttpHeaders.ContentType,
                    IDEMPOTENCY_KEY_HEADER,
                    DEVICE_ID_HEADER,
                    SESSION_TRANSPORT_HEADER,
                    HttpHeaders.XRequestId,
                ).joinToString(", ")
            val response =
                client.options("/cors-test") {
                    header(HttpHeaders.Origin, "https://allowed.example.com")
                    header(HttpHeaders.AccessControlRequestMethod, HttpMethod.Post.value)
                    header(HttpHeaders.AccessControlRequestHeaders, requestedHeaders)
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("https://allowed.example.com", response.headers[HttpHeaders.AccessControlAllowOrigin])
            assertTrue(
                response.headers[HttpHeaders.AccessControlAllowHeaders]
                    .orEmpty()
                    .split(",")
                    .any { it.trim().equals(IDEMPOTENCY_KEY_HEADER, ignoreCase = true) },
            )
            assertTrue(
                response.headers[HttpHeaders.AccessControlAllowHeaders]
                    .orEmpty()
                    .split(",")
                    .any { it.trim().equals(SESSION_TRANSPORT_HEADER, ignoreCase = true) },
            )
        }

    @Test
    fun `a preflight allows If-Match and If-None-Match and responses expose ETag and Location`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val requestedHeaders =
                listOf(
                    HttpHeaders.ContentType,
                    HttpHeaders.IfMatch,
                    HttpHeaders.IfNoneMatch,
                ).joinToString(", ")
            val preflight =
                client.options("/cors-test") {
                    header(HttpHeaders.Origin, "https://allowed.example.com")
                    header(HttpHeaders.AccessControlRequestMethod, HttpMethod.Patch.value)
                    header(HttpHeaders.AccessControlRequestHeaders, requestedHeaders)
                }

            assertEquals(HttpStatusCode.OK, preflight.status)
            val allowedHeaders =
                preflight.headers[HttpHeaders.AccessControlAllowHeaders]
                    .orEmpty()
                    .split(",")
                    .map(String::trim)
            assertTrue(allowedHeaders.any { it.equals(HttpHeaders.IfMatch, ignoreCase = true) })
            assertTrue(allowedHeaders.any { it.equals(HttpHeaders.IfNoneMatch, ignoreCase = true) })

            val response = client.get("/cors-test") { header(HttpHeaders.Origin, "https://allowed.example.com") }
            val exposedHeaders =
                response.headers[HttpHeaders.AccessControlExposeHeaders]
                    .orEmpty()
                    .split(",")
                    .map(String::trim)
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.ETag, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.Location, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals("RateLimit", ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals("RateLimit-Policy", ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.RetryAfter, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals("X-Idempotency-Replayed", ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.ContentDisposition, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.Allow, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals("Accept-Post", ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals("Accept-Patch", ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.WWWAuthenticate, ignoreCase = true) })
        }

    @Test
    fun `a preflight allows Last-Event-ID and Cache-Control headers`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val requestedHeaders =
                listOf("Last-Event-ID", HttpHeaders.CacheControl).joinToString(", ")
            val preflight =
                client.options("/cors-test") {
                    header(HttpHeaders.Origin, "https://allowed.example.com")
                    header(HttpHeaders.AccessControlRequestMethod, HttpMethod.Get.value)
                    header(HttpHeaders.AccessControlRequestHeaders, requestedHeaders)
                }

            assertEquals(HttpStatusCode.OK, preflight.status)
            val allowedHeaders =
                preflight.headers[HttpHeaders.AccessControlAllowHeaders]
                    .orEmpty()
                    .split(",")
                    .map(String::trim)
            assertTrue(allowedHeaders.any { it.equals("Last-Event-ID", ignoreCase = true) })
            assertTrue(allowedHeaders.any { it.equals(HttpHeaders.CacheControl, ignoreCase = true) })
        }

    @Test
    fun `a preflight allows DPoP and responses expose Deprecation, Sunset, and Link`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "app.cors.allowedHosts" to "allowed.example.com",
                        "ktor.environment" to "production",
                    )
            }
            application { installCorsTestRoute() }

            val preflight =
                client.options("/cors-test") {
                    header(HttpHeaders.Origin, "https://allowed.example.com")
                    header(HttpHeaders.AccessControlRequestMethod, HttpMethod.Post.value)
                    header(HttpHeaders.AccessControlRequestHeaders, "${HttpHeaders.Authorization}, DPoP")
                }

            assertEquals(HttpStatusCode.OK, preflight.status)
            val allowedHeaders =
                preflight.headers[HttpHeaders.AccessControlAllowHeaders]
                    .orEmpty()
                    .split(",")
                    .map(String::trim)
            assertTrue(allowedHeaders.any { it.equals("DPoP", ignoreCase = true) })

            val response = client.get("/cors-test") { header(HttpHeaders.Origin, "https://allowed.example.com") }
            val exposedHeaders =
                response.headers[HttpHeaders.AccessControlExposeHeaders]
                    .orEmpty()
                    .split(",")
                    .map(String::trim)
            assertTrue(exposedHeaders.any { it.equals(DEPRECATION_HEADER, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(SUNSET_HEADER, ignoreCase = true) })
            assertTrue(exposedHeaders.any { it.equals(HttpHeaders.Link, ignoreCase = true) })
        }

    @Test
    fun `cross-origin 413 payload too large includes Access-Control-Allow-Origin for allowed origins`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "allowed.example.com", environmentName = "production")
            application {
                installTestModules()
                routing {
                    routePost("/oversized") {
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val oversizedBody =
                object : io.ktor.http.content.OutgoingContent.NoContent() {
                    override val contentLength: Long = BodyLimit.GLOBAL.bytes + 1L
                }
            val allowedResponse =
                client.post("/oversized") {
                    header(HttpHeaders.Origin, "https://allowed.example.com")
                    setBody(oversizedBody)
                }
            assertEquals(HttpStatusCode.PayloadTooLarge, allowedResponse.status)
            assertEquals(
                "https://allowed.example.com",
                allowedResponse.headers[HttpHeaders.AccessControlAllowOrigin],
            )

            val disallowedResponse =
                client.post("/oversized") {
                    header(HttpHeaders.Origin, "https://evil.example.com")
                    setBody(oversizedBody)
                }
            assertEquals(HttpStatusCode.Forbidden, disallowedResponse.status)
            assertNull(disallowedResponse.headers[HttpHeaders.AccessControlAllowOrigin])
        }

    private fun Application.installCorsTestRoute() {
        configureCors()
        routing {
            get("/cors-test") { call.respond(HttpStatusCode.OK) }
        }
    }
}
