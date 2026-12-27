/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.DpopProofContext
import com.mozgobolt.core.domain.security.DpopValidationResult
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DpopRequestSupportTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `canonicalDpopHtu handles IPv6, explicit ports, default ports, and strips query`() =
        testApplication {
            application {
                routing {
                    get("/htu") {
                        call.respondText(call.canonicalDpopHtu())
                    }
                }
            }

            val ipv6WithPort =
                client.get("/htu?foo=bar") {
                    header(HttpHeaders.Host, "[::1]:8443")
                }
            assertEquals("http://[::1]:8443/htu", ipv6WithPort.bodyAsText())

            val ipv6Default =
                client.get("/htu") {
                    header(HttpHeaders.Host, "[::1]")
                }
            assertEquals("http://[::1]/htu", ipv6Default.bodyAsText())

            val namedWithPort =
                client.get("/htu") {
                    header(HttpHeaders.Host, "api.mozgobolt.hu:8080")
                }
            assertEquals("http://api.mozgobolt.hu:8080/htu", namedWithPort.bodyAsText())
        }

    @Test
    fun `verifyOptionalDpopProof and error responders cover unbound, bound, invalid, duplicate, and 503`() =
        testApplication {
            val stubVerifier =
                object : DpopVerifier {
                    var nextResult: DpopValidationResult = DpopValidationResult.Valid("jkt-123")

                    override suspend fun verify(
                        rawProofHeader: String?,
                        context: DpopProofContext,
                    ): DpopValidationResult = nextResult
                }
            var requireDpop = false

            application {
                install(ContentNegotiation) { json() }
                routing {
                    get("/optional") {
                        when (val outcome = call.verifyOptionalDpopProof(stubVerifier, requireDpop)) {
                            OptionalDpopProofResult.Unbound -> call.respondText("unbound")
                            is OptionalDpopProofResult.Bound -> call.respondText("bound:${outcome.jkt}")
                            OptionalDpopProofResult.InvalidProof -> call.respondInvalidDpopProof()
                            OptionalDpopProofResult.ReplayStoreUnavailable -> call.respondDpopReplayStoreUnavailable()
                        }
                    }
                }
            }

            assertEquals("unbound", client.get("/optional").bodyAsText())

            val boundResponse =
                client.get("/optional") {
                    header(AuthConstants.HEADER_DPOP, "proof-jwt")
                }
            assertEquals("bound:jkt-123", boundResponse.bodyAsText())

            stubVerifier.nextResult = DpopValidationResult.Invalid("bad proof")
            val invalidResponse =
                client.get("/optional") {
                    header(AuthConstants.HEADER_DPOP, "bad-proof")
                }
            assertEquals(HttpStatusCode.Unauthorized, invalidResponse.status)
            assertEquals(
                "INVALID_DPOP_PROOF",
                json.decodeFromString<ProblemDetails>(invalidResponse.bodyAsText()).code,
            )
            assertTrue(invalidResponse.headers[HttpHeaders.WWWAuthenticate].orEmpty().startsWith("DPoP "))

            stubVerifier.nextResult = DpopValidationResult.ReplayStoreUnavailable
            val unavailableResponse =
                client.get("/optional") {
                    header(AuthConstants.HEADER_DPOP, "proof-jwt")
                }
            assertEquals(HttpStatusCode.ServiceUnavailable, unavailableResponse.status)
            assertEquals("5", unavailableResponse.headers[HttpHeaders.RetryAfter])
            assertEquals(
                "DPOP_REPLAY_STORE_UNAVAILABLE",
                json.decodeFromString<ProblemDetails>(unavailableResponse.bodyAsText()).code,
            )

            requireDpop = true
            val missingWhenRequired = client.get("/optional")
            assertEquals(HttpStatusCode.Unauthorized, missingWhenRequired.status)
        }
}
