/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EarlyDataRejectionTest {
    @Test
    fun `unsafe methods with Early-Data 1 are rejected with 425 TOO_EARLY ProblemDetails`() =
        testApplication {
            installEarlyDataTestApp()

            val unsafeResponses =
                listOf(
                    client.post("/api/v1/early-data-items") { header("Early-Data", "1") },
                    client.put("/api/v1/early-data-items") { header("Early-Data", "1") },
                    client.patch("/api/v1/early-data-items") { header("Early-Data", "1") },
                    client.delete("/api/v1/early-data-items") { header("Early-Data", "1") },
                )

            for (response in unsafeResponses) {
                assertEquals(HttpStatusCode.TooEarly, response.status)
                assertTrue(response.contentType()?.match(ContentType.Application.ProblemJson) == true)
                val problem = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
                assertEquals("TOO_EARLY", problem.code)
                assertEquals(HttpStatusCode.TooEarly.value, problem.status)
            }
        }

    @Test
    fun `safe methods with Early-Data 1 are allowed`() =
        testApplication {
            installEarlyDataTestApp()

            val getResponse: HttpResponse = client.get("/api/v1/early-data-items") { header("Early-Data", "1") }
            val headResponse: HttpResponse = client.head("/api/v1/early-data-items") { header("Early-Data", "1") }
            val optionsResponse: HttpResponse =
                client.options("/api/v1/early-data-items") { header("Early-Data", "1") }

            assertEquals(HttpStatusCode.OK, getResponse.status)
            assertEquals(HttpStatusCode.OK, headResponse.status)
            assertEquals(HttpStatusCode.OK, optionsResponse.status)
        }

    @Test
    fun `POST without Early-Data or with Early-Data 0 is allowed`() =
        testApplication {
            installEarlyDataTestApp()

            val absentHeaderResponse = client.post("/api/v1/early-data-items")
            val zeroHeaderResponse =
                client.post("/api/v1/early-data-items") {
                    header("Early-Data", "0")
                }

            assertEquals(HttpStatusCode.OK, absentHeaderResponse.status)
            assertEquals(HttpStatusCode.OK, zeroHeaderResponse.status)
        }

    private fun ApplicationTestBuilder.installEarlyDataTestApp() {
        configureTestEnvironment()
        application {
            installTestModules()
            routing {
                apiV1 {
                    get("/early-data-items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                    options("/early-data-items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                    post("/early-data-items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                    put("/early-data-items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                    patch("/early-data-items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                    delete("/early-data-items") { call.respond(HttpStatusCode.OK, mapOf("ok" to true)) }
                }
            }
        }
    }
}
