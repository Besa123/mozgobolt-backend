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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun `IPv4-mapped IPv6 clients match IPv4 trusted CIDR and exact entries`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8", "203.0.113.7"))

        assertTrue(matcher.matches("::ffff:10.24.0.5"))
        assertTrue(matcher.matches("0:0:0:0:0:ffff:0a18:0005"))
        assertTrue(matcher.matches("::ffff:203.0.113.7"))
        assertFalse(matcher.matches("::ffff:203.0.113.8"))
    }

    @Test
    fun `IPv4-mapped IPv6 CIDR canonicalizes to its IPv4 prefix`() {
        val matcher = TrustedProxyMatcher(setOf("::ffff:10.0.0.0/104"))
        val expandedMatcher = TrustedProxyMatcher(setOf("0:0:0:0:0:ffff:0a00:0000/104"))

        assertTrue(matcher.matches("10.24.0.5"))
        assertTrue(matcher.matches("::ffff:10.24.0.5"))
        assertFalse(matcher.matches("11.24.0.5"))
        assertTrue(expandedMatcher.matches("10.24.0.5"))
    }

    @Test
    fun `IPv4-mapped IPv6 CIDR with prefix below 96 is ignored`() {
        val matcher = TrustedProxyMatcher(setOf("::ffff:10.0.0.0/95"))

        assertTrue(matcher.isEmpty())
        assertFalse(matcher.matches("10.0.0.1"))
        assertFalse(matcher.matches("::ffff:10.0.0.1"))
    }

    @Test
    fun `non-mapped IPv6 CIDR matching is unchanged`() {
        val matcher = TrustedProxyMatcher(setOf("2001:db8::/32"))

        assertTrue(matcher.matches("2001:db8::1"))
        assertTrue(matcher.matches("2001:0db8:0:0:0:0:0:1"))
        assertFalse(matcher.matches("2001:db9::1"))
    }

    @Test
    fun `extraction returns canonical IPv4 when the selected value is a mapped IPv4 literal`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8", "127.0.0.1"))
        val resolved =
            extractClientIpFromXForwardedFor(
                headerValues = listOf("198.51.100.1, 0:0:0:0:0:ffff:cb00:712a, 10.24.0.5"),
                trustedProxies = matcher,
            )

        assertEquals("203.0.113.42", resolved)
    }

    @Test
    fun `extraction canonicalizes a mapped first entry when the entire chain is trusted`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))
        val resolved =
            extractClientIpFromXForwardedFor(
                headerValues = listOf("::ffff:10.24.0.5, 10.0.0.1"),
                trustedProxies = matcher,
            )

        assertEquals("10.24.0.5", resolved)
    }

    @Test
    fun `extraction canonicalizes non-mapped IPv6 and rejects non-IP hostname values`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))

        assertEquals(
            "2001:db8:0:0:0:0:0:1",
            extractClientIpFromXForwardedFor(listOf("2001:db8::1, 10.0.0.1"), matcher),
        )
        assertNull(extractClientIpFromXForwardedFor(listOf("edge.example, 10.0.0.1"), matcher))
        assertNull(extractClientIpFromXForwardedFor(listOf("spoofed-rate-limit-key, 10.0.0.1"), matcher))
    }

    @Test
    fun `native IPv6 compressed and expanded literals canonicalize to the same value`() {
        val compressed = canonicalizeIpOrNull("2001:db8::1")
        val expanded = canonicalizeIpOrNull("2001:0db8:0000:0000:0000:0000:0000:0001")

        assertNotNull(compressed)
        assertEquals(compressed, expanded)
    }

    @Test
    fun `trusted mapped X-Forwarded-For is exposed as canonical origin host`() =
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
                        call.respondText(call.request.origin.remoteHost)
                    }
                }
            }

            val response =
                client.get("/origin") {
                    header(HttpHeaders.XForwardedFor, "::ffff:203.0.113.42")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("203.0.113.42", response.bodyAsText())
        }

    @Test
    fun `Forwarded parses IPv4, IPv4 with port, IPv6, and IPv6 with port`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))

        assertEquals(
            ForwardedResolution(clientIp = "192.0.2.43", scheme = null),
            resolveForwardedHeaders(listOf("for=192.0.2.43"), matcher),
        )
        assertEquals(
            ForwardedResolution(clientIp = "192.0.2.43", scheme = null),
            resolveForwardedHeaders(listOf("""for="192.0.2.43:4711""""), matcher),
        )
        assertEquals(
            ForwardedResolution(clientIp = "2001:db8:cafe:0:0:0:0:17", scheme = null),
            resolveForwardedHeaders(listOf("""for="[2001:db8:cafe::17]""""), matcher),
        )
        assertEquals(
            ForwardedResolution(clientIp = "2001:db8:cafe:0:0:0:0:17", scheme = null),
            resolveForwardedHeaders(listOf("""for="[2001:db8:cafe::17]:4711""""), matcher),
        )
    }

    @Test
    fun `Forwarded quote-aware splitting handles escaped quotes, backslashes, and delimiters inside quotes`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))
        val header = """host="edge,internal;for=203.0.113.99\"quote\\slash";for="198.51.100.7:8443";proto=HTTPS"""

        val resolution = resolveForwardedHeaders(listOf(header), matcher)

        assertEquals("198.51.100.7", resolution.clientIp)
        assertEquals("https", resolution.scheme)
    }

    @Test
    fun `Forwarded walks multi-hop proxies right-to-left and strips spoofed left-side entries`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8", "127.0.0.1"))
        val header =
            """for=203.0.113.99;proto=https, for="198.51.100.42:5000";proto=http, for=10.24.0.5;by=10.24.0.1"""

        val resolution = resolveForwardedHeaders(listOf(header), matcher)

        assertEquals("198.51.100.42", resolution.clientIp)
        assertEquals("http", resolution.scheme)
    }

    @Test
    fun `Forwarded inherits proto from client-facing trusted hop when rightmost proxy omits proto`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))
        val header = """for=198.51.100.42;Proto=HTTPS, for="[::ffff:10.24.0.5]:443""""

        val resolution = resolveForwardedHeaders(listOf(header), matcher)

        assertEquals("198.51.100.42", resolution.clientIp)
        assertEquals("https", resolution.scheme)
    }

    @Test
    fun `Forwarded rejects unknown, obfuscated, unclosed quotes, and invalid for values`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))

        val invalidHeaders =
            listOf(
                "for=unknown",
                """for="unknown"""",
                "for=_hidden",
                """for="_obfuscated"""",
                "for=unknown, for=10.0.0.5",
                "for=_hidden, for=10.0.0.5",
                """for="198.51.100.1""",
                "for=192.0.2.43:99999",
                "for=192.0.2.43:0",
                "for=2001:db8::1",
                """for="[192.0.2.43]"""",
                "for=edge.example",
                "proto=https",
                "for=198.51.100.1;for=198.51.100.2",
                "for=198.51.100.1;proto=http;proto=https",
            )

        invalidHeaders.forEach { badHeader ->
            val resolution = resolveForwardedHeaders(listOf(badHeader), matcher)
            assertNull(resolution.clientIp, "Expected null clientIp for header: $badHeader")
            assertNull(resolution.scheme, "Expected null scheme for header: $badHeader")
        }
    }

    @Test
    fun `Forwarded rejects non-http proto schemes without falling back to left-side proto`() {
        val matcher = TrustedProxyMatcher(setOf("10.0.0.0/8"))
        val resolution =
            resolveForwardedHeaders(
                listOf("for=198.51.100.42;proto=https, for=10.0.0.5;proto=ftp"),
                matcher,
            )

        assertEquals("198.51.100.42", resolution.clientIp)
        assertNull(resolution.scheme)
    }

    @Test
    fun `trusted proxy Forwarded sets remoteHost and resolvedRequestScheme in testApplication`() =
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
                        call.respondText("${call.request.origin.remoteHost}|${call.resolvedRequestScheme()}")
                    }
                }
            }

            val response =
                client.get("/origin") {
                    header(
                        HttpHeaders.Forwarded,
                        """for=203.0.113.99;proto=http, for="[2001:db8:cafe::17]:4711";proto=https""",
                    )
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("2001:db8:cafe:0:0:0:0:17|https", response.bodyAsText())
        }

    @Test
    fun `untrusted peer sending Forwarded cannot spoof client IP or scheme`() =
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
                        call.respondText("${call.request.origin.remoteHost}|${call.resolvedRequestScheme()}")
                    }
                }
            }

            val response =
                client.get("/origin") {
                    header(HttpHeaders.Forwarded, "for=198.51.100.77;proto=https")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("localhost|http", response.bodyAsText())
        }

    @Test
    fun `malformed Forwarded from trusted proxy never falls back to X-Forwarded-For or X-Forwarded-Proto`() =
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
                        call.respondText("${call.request.origin.remoteHost}|${call.resolvedRequestScheme()}")
                    }
                }
            }

            listOf("for=unknown", "for=_hidden", """for="unclosed""", "garbage").forEach { malformed ->
                val response =
                    client.get("/origin") {
                        header(HttpHeaders.Forwarded, malformed)
                        header(HttpHeaders.XForwardedFor, "198.51.100.77")
                        header(HttpHeaders.XForwardedProto, "https")
                    }

                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("localhost|http", response.bodyAsText())
            }
        }

    @Test
    fun `trusted proxy without Forwarded resolves X-Forwarded-Proto and rejects invalid schemes`() =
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
                        call.respondText("${call.request.origin.remoteHost}|${call.resolvedRequestScheme()}")
                    }
                }
            }

            val httpsResponse =
                client.get("/origin") {
                    header(HttpHeaders.XForwardedFor, "198.51.100.77")
                    header(HttpHeaders.XForwardedProto, "http, HTTPS")
                }
            assertEquals(HttpStatusCode.OK, httpsResponse.status)
            assertEquals("198.51.100.77|https", httpsResponse.bodyAsText())

            val invalidProtoResponse =
                client.get("/origin") {
                    header(HttpHeaders.XForwardedFor, "198.51.100.77")
                    header(HttpHeaders.XForwardedProto, "https, ftp")
                }
            assertEquals(HttpStatusCode.OK, invalidProtoResponse.status)
            assertEquals("198.51.100.77|http", invalidProtoResponse.bodyAsText())
        }
}
