/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DefaultHeadersConfigTest {
    @Test
    fun `security headers are present on every response`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application {
                configureDefaultHeaders()
                routing { get("/headers-test") { call.respond(HttpStatusCode.OK) } }
            }

            val response = client.get("/headers-test")

            assertEquals("nosniff", response.headers["X-Content-Type-Options"])
            assertEquals("DENY", response.headers["X-Frame-Options"])
            assertEquals("0", response.headers["X-XSS-Protection"])
            assertEquals("no-referrer", response.headers["Referrer-Policy"])
            assertNull(response.headers["Strict-Transport-Security"])
            assertEquals(
                "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
                response.headers["Content-Security-Policy"],
            )
            assertEquals("same-origin", response.headers["Cross-Origin-Opener-Policy"])
            assertEquals(listOf(DEFAULT_CACHE_CONTROL), response.headers.getAll("Cache-Control"))
            assertEquals("none", response.headers["X-Permitted-Cross-Domain-Policies"])
        }

    @Test
    fun `the Server and X-Powered-By headers are blanked out, not left at their defaults`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application {
                configureDefaultHeaders()
                routing { get("/headers-test") { call.respond(HttpStatusCode.OK) } }
            }

            val response = client.get("/headers-test")

            assertEquals("", response.headers["X-Powered-By"] ?: "")
            assertEquals("", response.headers["Server"] ?: "")
        }

    @Test
    fun `Strict-Transport-Security is emitted in production, staging, and when environment is missing`() {
        listOf("production", "staging", null).forEach { env ->
            testApplication {
                if (env != null) {
                    environment {
                        config = MapApplicationConfig("ktor.environment" to env)
                    }
                }
                application {
                    configureDefaultHeaders()
                    routing { get("/headers-test") { call.respond(HttpStatusCode.OK) } }
                }

                val response = client.get("/headers-test")

                assertEquals(
                    "max-age=63072000; includeSubDomains; preload",
                    response.headers["Strict-Transport-Security"],
                )
            }
        }
    }
}
