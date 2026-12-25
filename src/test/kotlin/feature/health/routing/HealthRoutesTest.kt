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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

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
    fun `ready reports unavailable when probing the database times out`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    infrastructureRoutes(
                        checkDatabaseReady = { throw SQLTimeoutException("database readiness probe timed out") },
                    )
                }
            }

            val response = client.get("/ready")

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertTrue(response.bodyAsText().contains("NOT_READY"))
        }

    @Test
    fun `ready with DataSource uses JDBC isValid readiness check`() =
        testApplication {
            var validResult = true
            var observedTimeoutSeconds = 0
            val dataSource =
                stubDataSource { timeoutSeconds ->
                    observedTimeoutSeconds = timeoutSeconds
                    validResult
                }
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(dataSource = dataSource, ioDispatcher = Dispatchers.IO) }
            }

            val okResponse = client.get("/ready")
            assertEquals(HttpStatusCode.OK, okResponse.status)
            assertEquals(3, observedTimeoutSeconds)

            validResult = false
            val downResponse = client.get("/ready")
            assertEquals(HttpStatusCode.ServiceUnavailable, downResponse.status)
            assertTrue(downResponse.bodyAsText().contains("NOT_READY"))
        }

    @Test
    fun `ready interrupts blocked JDBC isValid thread when caller cancels`() =
        testApplication {
            val probeStarted = CountDownLatch(1)
            val wasInterrupted = CountDownLatch(1)
            val dataSource =
                stubDataSource { _ ->
                    probeStarted.countDown()
                    try {
                        CountDownLatch(1).await()
                        true
                    } catch (_: InterruptedException) {
                        wasInterrupted.countDown()
                        Thread.currentThread().interrupt()
                        false
                    }
                }
            application {
                install(ContentNegotiation) { json() }
                routing { infrastructureRoutes(dataSource = dataSource, ioDispatcher = Dispatchers.IO) }
            }

            assertFailsWith<TimeoutCancellationException> {
                withTimeout(250.milliseconds) {
                    client.get("/ready")
                }
            }
            assertTrue(probeStarted.await(1, TimeUnit.SECONDS))
            assertTrue(wasInterrupted.await(2, TimeUnit.SECONDS))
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

    private fun stubDataSource(onIsValid: (Int) -> Boolean): DataSource {
        val connection =
            Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "isValid" -> onIsValid(args?.firstOrNull() as Int)
                    "close" -> Unit
                    else -> null
                }
            } as Connection
        return Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getConnection" -> connection
                else -> null
            }
        } as DataSource
    }
}
