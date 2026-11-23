/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.origin
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class ForwardedHeadersConfigTest {
    @Test
    fun `production with empty trustedProxies ignores X-Forwarded-For and X-Forwarded-Host`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "ktor.environment" to "production",
                        "app.security.trustedProxies" to "",
                    )
            }
            application {
                configureForwardedHeaders()
                routing {
                    get("/origin") {
                        call.respondText("${call.request.origin.remoteHost}|${call.request.origin.serverHost}")
                    }
                }
            }

            val response =
                client.get("/origin") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.99")
                    header(HttpHeaders.XForwardedHost, "evil.example")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("localhost|localhost", response.bodyAsText())
        }

    @Test
    fun `untrusted peer sending X-Forwarded-For cannot spoof client IP`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "ktor.environment" to "production",
                        "app.security.trustedProxies" to "10.0.0.0/8",
                    )
            }
            application {
                configureForwardedHeaders()
                routing {
                    get("/origin") {
                        call.respondText(call.request.origin.remoteHost)
                    }
                }
            }

            val response =
                client.get("/origin") {
                    header(HttpHeaders.XForwardedFor, "198.51.100.77")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("localhost", response.bodyAsText())
        }

    @Test
    fun `trusted proxy CIDR walks X-Forwarded-For right-to-left and ignores left-side spoofing`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8", "127.0.0.1"))
        val resolved =
            extractClientIpFromXForwardedFor(
                headerValues = listOf("198.51.100.1, 203.0.113.42, 10.24.0.5"),
                trustedProxies = matcher,
            )

        assertEquals("203.0.113.42", resolved)
    }

    @Test
    fun `trusted proxy exact IP resolves real client from X-Forwarded-For in testApplication`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "ktor.environment" to "production",
                        "app.security.trustedProxies" to "localhost,127.0.0.1",
                    )
            }
            application {
                configureForwardedHeaders()
                routing {
                    get("/origin") {
                        call.respondText("${call.request.origin.remoteHost}|${call.request.origin.serverHost}")
                    }
                }
            }

            val response =
                client.get("/origin") {
                    header(HttpHeaders.XForwardedFor, "198.51.100.1, 203.0.113.42")
                    header(HttpHeaders.XForwardedHost, "evil.example")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("203.0.113.42|localhost", response.bodyAsText())
        }
}
