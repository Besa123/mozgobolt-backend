/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.observability.AuditRequestContext
import com.mozgobolt.core.observability.AuditSourceIpHasher
import com.mozgobolt.core.observability.currentAuditRequestContext
import com.mozgobolt.core.observability.currentAuditRequestContextFromThread
import com.mozgobolt.core.observability.withAuditRequestContext
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityAuditLogTest {
    @Test
    fun `sanitizeToken strips control characters trims whitespace and bounds length`() {
        assertNull(ExposedSecurityAuditLog.sanitizeToken(null, 32))
        assertNull(ExposedSecurityAuditLog.sanitizeToken("   \n\t\r  ", 32))
        assertEquals(
            "req-123",
            ExposedSecurityAuditLog.sanitizeToken("  req-\u00001\n2\r3  ", 32),
        )
        assertEquals(
            "abcdef",
            ExposedSecurityAuditLog.sanitizeToken("abcdefghij", 6),
        )
    }

    @Test
    fun `AuditSourceIpHasher produces a domain-separated 64-char hex HMAC and never leaks raw IP`() {
        val keyA = UUID.randomUUID().toString()
        val keyB = UUID.randomUUID().toString()
        val hasherA = AuditSourceIpHasher(keyA)
        val hasherB = AuditSourceIpHasher(keyB)

        val digest1 = hasherA.hash("ip:198.51.100.42")
        val digest2 = hasherA.hash("ip:198.51.100.42")
        val digestDifferentIp = hasherA.hash("ip:198.51.100.43")
        val digestDifferentKey = hasherB.hash("ip:198.51.100.42")

        assertEquals(64, digest1.length)
        assertTrue(digest1.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(digest1.contains("198.51.100.42"))
        assertEquals(digest1, digest2)
        assertNotEquals(digest1, digestDifferentIp)
        assertNotEquals(digest1, digestDifferentKey)
    }

    @Test
    fun `withAuditRequestContext propagates across coroutine dispatchers and restores cleanly`() =
        runBlocking {
            assertNull(currentAuditRequestContext())
            assertNull(currentAuditRequestContextFromThread())

            val expected = AuditRequestContext(requestId = UUID.randomUUID().toString(), sourceIpHash = "a".repeat(64))
            withAuditRequestContext(expected) {
                assertEquals(expected, currentAuditRequestContext())
                withContext(Dispatchers.IO) {
                    assertEquals(expected, currentAuditRequestContext())
                    assertEquals(expected, currentAuditRequestContextFromThread())
                }
                assertEquals(expected, currentAuditRequestContextFromThread())
            }

            assertNull(currentAuditRequestContext())
            assertNull(currentAuditRequestContextFromThread())
        }

    @Test
    fun `HTTP request pipeline captures CallId and keyed sourceIpHash without raw IP`() =
        testApplication {
            configureTestEnvironment()
            var captured: AuditRequestContext? = null
            application {
                installTestModules()
                routing {
                    get("/audit-ctx-probe") {
                        withContext(Dispatchers.IO) {
                            captured = currentAuditRequestContextFromThread()
                        }
                        call.respondText("ok")
                    }
                }
            }

            val requestUuid = UUID.randomUUID().toString()
            val response =
                client.get("/audit-ctx-probe") {
                    header(HttpHeaders.XRequestId, requestUuid)
                    header("X-Forwarded-For", "198.51.100.77, 127.0.0.1")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val context = assertNotNull(captured)
            assertEquals(requestUuid, context.requestId)
            val ipHash = assertNotNull(context.sourceIpHash)
            assertEquals(64, ipHash.length)
            assertTrue(ipHash.all { it in '0'..'9' || it in 'a'..'f' })
            assertFalse(ipHash.contains("198.51.100.77"))
        }

    @Test
    fun `configureAuditRequestContext fails closed in production when AUDIT_IP_HMAC_KEY is blank`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                testApplication {
                    configureTestEnvironment(environmentName = "production", auditIpHmacKey = "")
                    application {
                        installTestModules()
                    }
                    startApplication()
                }
            }

        assertContains(failure.message.orEmpty(), "AUDIT_IP_HMAC_KEY")
    }
}
