/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PreconditionsTest {
    @Test
    fun `strongVersionEtag formats positive versions and rejects non-positive values`() {
        assertEquals("\"v1\"", strongVersionEtag(1L))
        assertEquals("\"v42\"", strongVersionEtag(42L))
        assertFailsWith<IllegalArgumentException> { strongVersionEtag(0L) }
        assertFailsWith<IllegalArgumentException> { strongVersionEtag(-5L) }
    }

    @Test
    fun `parseIfMatchVersion distinguishes missing invalid and valid strong version tags`() {
        assertEquals(IfMatchParseResult.Missing, parseIfMatchVersion(null))
        assertEquals(IfMatchParseResult.Missing, parseIfMatchVersion(emptyList()))
        assertEquals(IfMatchParseResult.Missing, parseIfMatchVersion(listOf("", "   ")))

        assertEquals(IfMatchParseResult.Matched(3L), parseIfMatchVersion(listOf("\"v3\"")))
        assertEquals(IfMatchParseResult.Matched(12L), parseIfMatchVersion(listOf("  \"v12\"  ")))

        val invalidValues =
            listOf(
                listOf("W/\"v1\""),
                listOf("*"),
                listOf("v1"),
                listOf("\"v0\""),
                listOf("\"v01\""),
                listOf("\"1\""),
                listOf(""" "v1", "v2" """.trim()),
                listOf("\"v1\"", "\"v2\""),
                listOf("\"v999999999999999999999999999\""),
                listOf(""" "v1" """.trim() + "\n"),
            )
        invalidValues.forEach { raw ->
            assertEquals(IfMatchParseResult.Invalid, parseIfMatchVersion(raw), "expected Invalid for $raw")
        }
    }

    @Test
    fun `requireIfMatchVersionOrRespond enforces 428 on missing and 412 on malformed headers`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    patch("/items") {
                        val expectedVersion = call.requireIfMatchVersionOrRespond() ?: return@patch
                        call.setVersionEtag(expectedVersion + 1L)
                        call.respondText("ok:$expectedVersion")
                    }
                }
            }

            val missing = client.patch("/items")
            assertEquals(HttpStatusCode.PreconditionRequired, missing.status)
            assertEquals("PRECONDITION_REQUIRED", Json.decodeFromString<ProblemDetails>(missing.bodyAsText()).code)

            listOf("W/\"v1\"", "*", "v1", """ "v1", "v2" """.trim()).forEach { badHeader ->
                val invalid = client.patch("/items") { header(HttpHeaders.IfMatch, badHeader) }
                assertEquals(HttpStatusCode.PreconditionFailed, invalid.status)
                assertEquals(
                    "PRECONDITION_FAILED",
                    Json.decodeFromString<ProblemDetails>(invalid.bodyAsText()).code,
                )
            }

            val matched = client.patch("/items") { header(HttpHeaders.IfMatch, "\"v3\"") }
            assertEquals(HttpStatusCode.OK, matched.status)
            assertEquals("\"v4\"", matched.headers[HttpHeaders.ETag])
            assertEquals("ok:3", matched.bodyAsText())
        }

    @Test
    fun `matchesIfNoneMatch responds 304 with ETag for weak strong and wildcard tags`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    get("/items") {
                        val currentVersion = 2L
                        if (call.matchesIfNoneMatch(currentVersion)) {
                            call.respondNotModifiedWithEtag(currentVersion)
                        } else {
                            call.setVersionEtag(currentVersion)
                            call.respondText("payload")
                        }
                    }
                }
            }

            listOf("\"v2\"", "W/\"v2\"", "*", """ "v1", W/"v2" """.trim()).forEach { headerValue ->
                val notModified = client.get("/items") { header(HttpHeaders.IfNoneMatch, headerValue) }
                assertEquals(HttpStatusCode.NotModified, notModified.status)
                assertEquals("\"v2\"", notModified.headers[HttpHeaders.ETag])
            }

            val stale = client.get("/items") { header(HttpHeaders.IfNoneMatch, "\"v1\"") }
            assertEquals(HttpStatusCode.OK, stale.status)
            assertEquals("\"v2\"", stale.headers[HttpHeaders.ETag])
            assertEquals("payload", stale.bodyAsText())
        }
}
