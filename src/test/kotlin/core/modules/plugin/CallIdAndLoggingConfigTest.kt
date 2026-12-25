/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.security.AuthConstants.PROTECT_ENDPOINT_JWT
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.testAccessTokenFor
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.log
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CallIdAndLoggingConfigTest {
    private val canonicalUuidRegex =
        Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @Test
    fun `canonical 36-char UUID X-Request-Id is preserved while non-canonical values are regenerated`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    get("/ping") { call.respondText("ok") }
                }
            }

            val validUuid = UUID.randomUUID().toString()
            val preserved =
                client.get("/ping") {
                    header(HttpHeaders.XRequestId, validUuid)
                }
            assertEquals(HttpStatusCode.OK, preserved.status)
            assertEquals(validUuid, preserved.headers[HttpHeaders.XRequestId])

            listOf(
                "1-2-3-4-5",
                "not-a-uuid",
                "${validUuid}extra",
                "00000000-0000-0000-0000-00000000000g",
            ).forEach { invalidId ->
                val regenerated =
                    client.get("/ping") {
                        header(HttpHeaders.XRequestId, invalidId)
                    }
                val echoed = assertNotNull(regenerated.headers[HttpHeaders.XRequestId])
                assertNotEquals(invalidId, echoed)
                assertTrue(canonicalUuidRegex.matches(echoed), "Expected canonical UUID, got $echoed")
            }
        }

    @Test
    fun `access log replaces 404 paths with unmatched placeholder, strips control chars, and logs userId`() =
        testApplication {
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            var logger: Logger? = null

            configureTestEnvironment()
            application {
                installTestModules()
                logger = (log as Logger).also { it.addAppender(appender) }
                routing {
                    get("/items/{id}") {
                        call.respondText("item")
                    }
                    authenticate(PROTECT_ENDPOINT_JWT) {
                        get("/whoami") {
                            call.respondText("authenticated")
                        }
                    }
                }
            }

            try {
                val attackerPath = "/api/v1/secret-probe-${UUID.randomUUID()}"
                val notFoundResponse = client.get(attackerPath)
                assertEquals(HttpStatusCode.NotFound, notFoundResponse.status)

                val okResponse = client.get("/items/42")
                assertEquals(HttpStatusCode.OK, okResponse.status)

                val token = testAccessTokenFor(userId = 777L)
                val authResponse =
                    client.get("/whoami") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                assertEquals(HttpStatusCode.OK, authResponse.status)

                val messages = appender.list.map { it.formattedMessage }
                assertTrue(messages.any { it.contains("404 Not Found | GET /<unmatched> |") })
                assertFalse(messages.any { it.contains(attackerPath) })
                assertTrue(messages.any { it.contains("200 OK | GET /items/42 |") })
                assertFalse(messages.any { it.contains('\r') || it.contains('\n') })
                assertTrue(messages.any { it.contains("200 OK | GET /whoami |") && it.contains("| userId=777") })
            } finally {
                logger?.detachAppender(appender)
                appender.stop()
            }
        }

    @Test
    fun `sanitizeLoggedPath strips ISO control characters and Unicode line separators`() {
        val raw = "/path\r\nwith\u0000control\u001bchars\u2028and\u2029sep"
        assertEquals("/pathwithcontrolcharsandsep", sanitizeLoggedPath(raw))
    }
}
