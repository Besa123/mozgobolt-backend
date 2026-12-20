/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.health.routing

import com.mozgobolt.core.data.messaging.NoOpMessageRelay
import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.di.MESSAGE_RELAY_ATTRIBUTE
import com.mozgobolt.core.domain.messaging.MessageRelay
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class HealthRoutesTest {
    @Test
    fun `health reports liveness without probing the database`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(checkDatabaseReady = { error("health must not probe database") }) }
            }

            val response = client.get("/health")

            assertEquals(HttpStatusCode.OK, response.status)
        }

    @Test
    fun `ready reports ready when the database probe succeeds`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(checkDatabaseReady = { true }) }
            }

            val response = client.get("/ready")

            assertEquals(HttpStatusCode.OK, response.status)
        }

    @Test
    fun `ready reports unavailable when the database probe throws`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(checkDatabaseReady = { throw SQLException("could not connect") }) }
            }

            val response = client.get("/ready")

            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertTrue(body.contains("NOT_READY"))
            assertFalse(body.contains("DATABASE_UNAVAILABLE"))
        }

    @Test
    fun `ready reports unavailable when the database probe returns false`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(checkDatabaseReady = { false }) }
            }

            val response = client.get("/ready")

            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertTrue(body.contains("NOT_READY"))
            assertFalse(body.contains("DATABASE_UNAVAILABLE"))
        }

    @Test
    fun `ready reports unavailable when the message relay is disconnected`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                attributes.put(
                    MESSAGE_RELAY_ATTRIBUTE,
                    object : MessageRelay by NoOpMessageRelay() {
                        override val isReady = false
                    },
                )
                routing { infrastructureRoutes(checkDatabaseReady = { true }) }
            }

            val response = client.get("/ready")

            val body = response.bodyAsText()
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertTrue(body.contains("NOT_READY"))
            assertFalse(body.contains("MESSAGE_RELAY_UNAVAILABLE"))
        }

    @Test
    fun `ready returns unavailable when probing the database stalls`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    infrastructureRoutes(
                        checkDatabaseReady = {
                            delay(10.seconds)
                            true
                        },
                    )
                }
            }

            val response = withTimeout(5.seconds) { client.get("/ready") }

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        }

    @Test
    fun `startup reports unavailable before boot completes and ok after`() =
        testApplication {
            val lifecycle = ApplicationLifecycleState()
            application {
                install(ContentNegotiation) { json() }
                attributes.put(APP_LIFECYCLE_ATTRIBUTE, lifecycle)
                routing { infrastructureRoutes(checkDatabaseReady = { true }) }
            }

            val beforeStart = client.get("/startup")
            assertEquals(HttpStatusCode.ServiceUnavailable, beforeStart.status)
            assertTrue(beforeStart.bodyAsText().contains("STARTING"))

            lifecycle.markStarted()
            val afterStart = client.get("/startup")
            assertEquals(HttpStatusCode.OK, afterStart.status)
        }

    @Test
    fun `ready reports starting before boot and draining takes precedence over starting`() =
        testApplication {
            val lifecycle = ApplicationLifecycleState()
            application {
                install(ContentNegotiation) { json() }
                attributes.put(APP_LIFECYCLE_ATTRIBUTE, lifecycle)
                routing { infrastructureRoutes(checkDatabaseReady = { error("lifecycle must short-circuit probe") }) }
            }

            val beforeStart = client.get("/ready")
            assertEquals(HttpStatusCode.ServiceUnavailable, beforeStart.status)
            assertTrue(beforeStart.bodyAsText().contains("STARTING"))

            lifecycle.markDraining()
            val draining = client.get("/ready")
            assertEquals(HttpStatusCode.ServiceUnavailable, draining.status)
            assertTrue(draining.bodyAsText().contains("SERVER_DRAINING"))
        }

    @Test
    fun `ready reports server draining immediately without probing dependencies`() =
        testApplication {
            val lifecycle = ApplicationLifecycleState().apply { markStarted() }
            application {
                install(ContentNegotiation) { json() }
                attributes.put(APP_LIFECYCLE_ATTRIBUTE, lifecycle)
                routing { infrastructureRoutes(checkDatabaseReady = { error("draining must short-circuit probe") }) }
            }

            lifecycle.markDraining()
            val response = client.get("/ready")

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertTrue(response.bodyAsText().contains("SERVER_DRAINING"))
        }

    @Test
    fun `security txt is served as utf8 plain text with rfc 9116 fields`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(checkDatabaseReady = { true }) }
            }

            val response = client.get("/.well-known/security.txt")
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType.Text.Plain.withCharset(Charsets.UTF_8), response.contentType())
            assertTrue(body.contains("Contact:"))
            assertTrue(body.contains("Expires:"))
            assertTrue(body.contains("Preferred-Languages:"))
            assertTrue(body.contains("Canonical:"))
        }
}
