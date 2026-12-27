/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DeprecationHeadersTest {
    @Test
    fun `deprecatedEndpoint emits RFC 9745 Deprecation, RFC 8594 Sunset, and RFC 8288 Link headers`() =
        testApplication {
            val deprecatedAt = Instant.parse("2026-06-01T12:00:00Z")
            val sunsetAt = Instant.parse("2026-12-31T23:59:59Z")

            application {
                routing {
                    deprecatedEndpoint(
                        deprecatedAt = deprecatedAt,
                        sunsetAt = sunsetAt,
                        link = "https://docs.example.com/migrations/v2",
                    ) {
                        get("/legacy") {
                            call.respondText("ok")
                        }
                    }
                    get("/current") {
                        call.respondText("current")
                    }
                }
            }

            val deprecatedResponse = client.get("/legacy")
            assertEquals(HttpStatusCode.OK, deprecatedResponse.status)
            assertEquals("@${deprecatedAt.epochSecond}", deprecatedResponse.headers[DEPRECATION_HEADER])
            assertEquals("Thu, 31 Dec 2026 23:59:59 GMT", deprecatedResponse.headers[SUNSET_HEADER])
            assertEquals(
                """<https://docs.example.com/migrations/v2>; rel="sunset"""",
                deprecatedResponse.headers[HttpHeaders.Link],
            )
            assertEquals(
                sunsetAt,
                ZonedDateTime
                    .parse(deprecatedResponse.headers[SUNSET_HEADER], DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant(),
            )

            val currentResponse = client.get("/current")
            assertEquals(HttpStatusCode.OK, currentResponse.status)
            assertNull(currentResponse.headers[DEPRECATION_HEADER])
            assertNull(currentResponse.headers[SUNSET_HEADER])
            assertNull(currentResponse.headers[HttpHeaders.Link])
        }

    @Test
    fun `deprecatedEndpoint supports optional sunsetAt and link parameters and sibling deprecated blocks`() =
        testApplication {
            val deprecatedAt = Instant.parse("2026-01-15T00:00:00Z")
            val sunsetAt = Instant.parse("2026-03-01T09:30:00Z")

            application {
                routing {
                    deprecatedEndpoint(deprecatedAt = deprecatedAt) {
                        get("/only-deprecated") {
                            call.respondText("only-deprecated")
                        }
                    }
                    deprecatedEndpoint(deprecatedAt = deprecatedAt, sunsetAt = sunsetAt) {
                        get("/with-sunset") {
                            call.respondText("with-sunset")
                        }
                    }
                    deprecatedEndpoint(
                        deprecatedAt = deprecatedAt,
                        sunsetAt = deprecatedAt,
                        link = "/api/v2/replacement?mode=strict#notes",
                    ) {
                        get("/with-relative-link") {
                            call.respondText("with-relative-link")
                        }
                    }
                }
            }

            val onlyDeprecated = client.get("/only-deprecated")
            assertEquals("@${deprecatedAt.epochSecond}", onlyDeprecated.headers[DEPRECATION_HEADER])
            assertNull(onlyDeprecated.headers[SUNSET_HEADER])
            assertNull(onlyDeprecated.headers[HttpHeaders.Link])

            val withSunset = client.get("/with-sunset")
            assertEquals("@${deprecatedAt.epochSecond}", withSunset.headers[DEPRECATION_HEADER])
            assertEquals("Sun, 01 Mar 2026 09:30:00 GMT", withSunset.headers[SUNSET_HEADER])
            assertNull(withSunset.headers[HttpHeaders.Link])

            val withRelativeLink = client.get("/with-relative-link")
            assertEquals("@${deprecatedAt.epochSecond}", withRelativeLink.headers[DEPRECATION_HEADER])
            assertEquals("Thu, 15 Jan 2026 00:00:00 GMT", withRelativeLink.headers[SUNSET_HEADER])
            assertEquals(
                """</api/v2/replacement?mode=strict#notes>; rel="sunset"""",
                withRelativeLink.headers[HttpHeaders.Link],
            )
        }

    @Test
    fun `deprecatedEndpoint composes cleanly inside protectedApi and anyAuthenticatedRole`() =
        testApplication {
            configureTestEnvironment()
            val deprecatedAt = Instant.parse("2026-05-01T08:00:00Z")
            val sunsetAt = Instant.parse("2026-09-01T00:00:00Z")

            application {
                installTestModules()
                routing {
                    protectedApi {
                        anyAuthenticatedRole {
                            deprecatedEndpoint(
                                deprecatedAt = deprecatedAt,
                                sunsetAt = sunsetAt,
                                link = "/api/v2/items",
                            ) {
                                get("/api/v1/items") {
                                    call.respondText("v1-items")
                                }
                            }
                        }
                    }
                }
            }

            val unauthorized = client.get("/api/v1/items")
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

            val authorized =
                client.get("/api/v1/items") {
                    bearerAuth(testAccessTokenFor(userId = 1L, role = "BUYER"))
                }
            assertEquals(HttpStatusCode.OK, authorized.status)
            assertEquals("@${deprecatedAt.epochSecond}", authorized.headers[DEPRECATION_HEADER])
            assertEquals("Tue, 01 Sep 2026 00:00:00 GMT", authorized.headers[SUNSET_HEADER])
            assertEquals("""</api/v2/items>; rel="sunset"""", authorized.headers[HttpHeaders.Link])
        }

    @Test
    fun `deprecatedEndpoint rejects sunsetAt earlier than deprecatedAt at registration time`() =
        testApplication {
            val deprecatedAt = Instant.parse("2026-06-01T12:00:00Z")
            val earlierSunset = deprecatedAt.minusSeconds(1)

            application {
                routing {
                    assertFailsWith<IllegalArgumentException> {
                        deprecatedEndpoint(deprecatedAt = deprecatedAt, sunsetAt = earlierSunset) {
                            get("/invalid") {
                                call.respondText("unreachable")
                            }
                        }
                    }
                }
            }
        }

    @Test
    fun `deprecatedEndpoint rejects invalid, non-https, or injectable link values at registration time`() =
        testApplication {
            val deprecatedAt = Instant.parse("2026-06-01T12:00:00Z")
            val invalidLinks =
                listOf(
                    "",
                    "   ",
                    "docs/v2",
                    "//evil.example.com/v2",
                    """/\evil.example.com""",
                    "http://docs.example.com/v2",
                    "javascript:alert(1)",
                    "https://user:pass@docs.example.com/v2",
                    "https://",
                    "https://docs.example.com/v2?next=<script>",
                    "https://docs.example.com/v2>; rel=\"alternate\"",
                    "/api/v2\r\nX-Injected: true",
                    "/api/v2\u0000",
                    "/api/v2 with spaces",
                )

            application {
                routing {
                    invalidLinks.forEach { badLink ->
                        assertFailsWith<IllegalArgumentException>(
                            message = "Expected rejection for link: $badLink",
                        ) {
                            deprecatedEndpoint(deprecatedAt = deprecatedAt, link = badLink) {
                                get("/invalid-link") {
                                    call.respondText("unreachable")
                                }
                            }
                        }
                    }
                }
            }
        }
}
