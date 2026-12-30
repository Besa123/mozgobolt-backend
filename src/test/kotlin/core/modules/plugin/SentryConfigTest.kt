/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.AppConfig
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.testApplication
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.protocol.Geo
import io.sentry.protocol.Message
import io.sentry.protocol.Request
import io.sentry.protocol.SentryException
import io.sentry.protocol.User
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class SentryConfigTest {
    @Test
    fun `a blank DSN leaves Sentry disabled`() {
        Sentry.close()
        try {
            testApplication {
                configureTestEnvironment()
                application {
                    installTestModules()
                    dependencies { provide<AppConfig> { testConfig(dsn = "") } }
                    configureSentry()
                }

                assertFalse(Sentry.isEnabled())
            }
        } finally {
            Sentry.close()
        }
    }

    @Test
    fun `a configured DSN installs environment stacktrace tags and remote host filtering`() {
        Sentry.close()
        try {
            testApplication {
                configureTestEnvironment(environmentName = "production")
                val dsn = "https://public@o0.ingest.sentry.io/123"
                application {
                    installTestModules()
                    dependencies { provide<AppConfig> { testConfig(dsn) } }
                    val config: AppConfig by dependencies
                    assertEquals(dsn, config.sentry.dsn)
                    configureSentry()
                    val options = Sentry.getCurrentScopes().options
                    assertEquals(dsn, options.dsn)
                    assertTrue(Sentry.isEnabled(), "Sentry should be enabled for DSN ${options.dsn ?: "<null>"}")
                    assertEquals("production", options.environment)
                    assertFalse(options.isDebug)
                    assertTrue(options.isAttachStacktrace)
                    assertEquals(listOf("requestId", "method"), options.contextTags)

                    val event = SentryEvent()
                    val mdc =
                        mutableMapOf(
                            "remoteHost" to "127.0.0.1",
                            "userId" to "123",
                            "deviceId" to "device-1",
                            "userAgent" to "browser",
                            "requestId" to "request-1",
                            "method" to "GET",
                            "path" to "/api/v1/users/me",
                        )
                    event.contexts["MDC"] = mdc
                    val filtered = options.beforeSend!!.execute(event, Hint())

                    assertSame(event, filtered)
                    assertEquals(
                        mapOf(
                            "requestId" to "request-1",
                            "method" to "GET",
                            "path" to "/api/v1/users/me",
                        ),
                        filtered?.contexts?.get("MDC"),
                    )
                }
            }
        } finally {
            Sentry.close()
        }
    }

    @Test
    fun `beforeSend scrubs runtime-generated sentinels from request headers cookies query body and user PII`() {
        Sentry.close()
        try {
            testApplication {
                configureTestEnvironment(environmentName = "production")
                val dsn = "https://public@o0.ingest.sentry.io/123"
                val sentinel = UUID.randomUUID().toString()
                application {
                    installTestModules()
                    dependencies { provide<AppConfig> { testConfig(dsn) } }
                    configureSentry()
                    val options = Sentry.getCurrentScopes().options

                    val event =
                        SentryEvent().apply {
                            serverName = "prod-api-node-1"
                            request =
                                Request().apply {
                                    headers = mutableMapOf("Authorization" to sentinel)
                                    cookies = "session=$sentinel"
                                    queryString = "token=$sentinel"
                                    fragment = "token=$sentinel"
                                    data = sentinel
                                    envs = mutableMapOf("REMOTE_ADDR" to sentinel)
                                    others = mutableMapOf("X-Forwarded-For" to "203.0.113.10")
                                    url = "https://api.example.com/v1/auth?token=$sentinel#frag=$sentinel"
                                }
                            user =
                                User().apply {
                                    id = "42"
                                    email = "$sentinel@example.com"
                                    ipAddress = "203.0.113.10"
                                    username = sentinel
                                    @Suppress("DEPRECATION")
                                    name = "Test Person"
                                    geo = Geo().apply { city = "Budapest" }
                                    data = mutableMapOf("phone" to "+361234567")
                                }
                            contexts["MDC"] = mutableMapOf("userId" to sentinel, "requestId" to "req-1")
                        }

                    val filtered = options.beforeSend!!.execute(event, Hint())!!
                    assertNull(filtered.serverName)
                    assertNull(filtered.request?.headers)
                    assertNull(filtered.request?.cookies)
                    assertNull(filtered.request?.queryString)
                    assertNull(filtered.request?.fragment)
                    assertNull(filtered.request?.data)
                    assertNull(filtered.request?.envs)
                    assertNull(filtered.request?.others)
                    assertEquals("https://api.example.com/v1/auth", filtered.request?.url)
                    assertNull(filtered.user?.id)
                    assertNull(filtered.user?.email)
                    assertNull(filtered.user?.ipAddress)
                    assertNull(filtered.user?.username)
                    @Suppress("DEPRECATION")
                    assertNull(filtered.user?.name)
                    assertNull(filtered.user?.geo)
                    assertNull(filtered.user?.data)
                    assertEquals(mapOf("requestId" to "req-1"), filtered.contexts["MDC"])
                }
            }
        } finally {
            Sentry.close()
        }
    }

    @Test
    fun `scrubSentryEvent handles immutable MDC maps and strips all sensitive MDC keys`() {
        val sentinel = UUID.randomUUID().toString()
        val immutableMdc =
            java.util.Map.ofEntries(
                java.util.Map.entry("userId", sentinel),
                java.util.Map.entry("deviceId", sentinel),
                java.util.Map.entry("userAgent", "agent-$sentinel"),
                java.util.Map.entry("remoteHost", "198.51.100.1"),
                java.util.Map.entry("authorization", "Bearer $sentinel"),
                java.util.Map.entry("cookie", "sid=$sentinel"),
                java.util.Map.entry("token", sentinel),
                java.util.Map.entry("password", sentinel),
                java.util.Map.entry("secret", sentinel),
                java.util.Map.entry("email", "user-$sentinel@example.com"),
                java.util.Map.entry("ip", "198.51.100.2"),
                java.util.Map.entry("requestId", "req-$sentinel"),
                java.util.Map.entry("method", "POST"),
            )
        val event = SentryEvent().apply { contexts["MDC"] = immutableMdc }

        val scrubbed = scrubSentryEvent(event)

        assertEquals(
            mapOf("requestId" to "req-$sentinel", "method" to "POST"),
            scrubbed.contexts["MDC"],
        )
    }

    @Test
    fun `scrubSentryEvent redacts messages, exception values, extras, and tags including raw path`() {
        val bearerValue = UUID.randomUUID().toString()
        val jwt = syntheticJwt()
        val email = "person-${UUID.randomUUID()}@example.com"
        val event =
            SentryEvent().apply {
                message =
                    Message().apply {
                        formatted = "Auth failed for $email with Bearer $bearerValue"
                        message = "JWT=$jwt"
                        params = listOf("Bearer $bearerValue", email)
                    }
                exceptions =
                    listOf(
                        SentryException().apply {
                            type = "IllegalStateException"
                            value = "Denied $email token=$jwt header=Bearer $bearerValue"
                        },
                    )
                setExtra("password", bearerValue)
                setExtra("token", jwt)
                setExtra("detail", "User $email sent Bearer $bearerValue")
                setExtra("nested", mapOf("email" to email, "note" to "jwt=$jwt"))
                setTag("path", "/api/v1/users/me")
                setTag("userId", "42")
                setTag("token", jwt)
                setTag("operation", "login for $email")
            }

        val scrubbed = scrubSentryEvent(event)

        val msg = assertNotNull(scrubbed.message)
        assertFalse(msg.formatted.orEmpty().contains(bearerValue))
        assertFalse(msg.formatted.orEmpty().contains(email))
        assertTrue(msg.formatted.orEmpty().contains("[REDACTED]"))
        assertEquals("JWT=[REDACTED]", msg.message)
        assertEquals(listOf("[REDACTED]", "[REDACTED]"), msg.params)

        val exValue = assertNotNull(scrubbed.exceptions?.single()?.value)
        assertFalse(exValue.contains(email))
        assertFalse(exValue.contains(jwt))
        assertFalse(exValue.contains(bearerValue))
        assertTrue(exValue.contains("[REDACTED]"))

        val extras = assertNotNull(scrubbed.extras)
        assertFalse(extras.containsKey("password"))
        assertFalse(extras.containsKey("token"))
        assertEquals("User [REDACTED] sent [REDACTED]", extras["detail"])
        assertEquals(mapOf("note" to "jwt=[REDACTED]"), extras["nested"])

        val tags = assertNotNull(scrubbed.tags)
        assertFalse(tags.containsKey("path"))
        assertFalse(tags.containsKey("userId"))
        assertFalse(tags.containsKey("token"))
        assertEquals("login for [REDACTED]", tags["operation"])
    }

    @Test
    fun `configureSentry registers beforeBreadcrumb and scrubSentryBreadcrumb redacts data and message`() {
        Sentry.close()
        try {
            testApplication {
                configureTestEnvironment(environmentName = "production")
                application {
                    installTestModules()
                    dependencies { provide<AppConfig> { testConfig("https://public@o0.ingest.sentry.io/123") } }
                    configureSentry()

                    val options = Sentry.getCurrentScopes().options
                    val callback = assertNotNull(options.beforeBreadcrumb)
                    val bearer = UUID.randomUUID().toString()
                    val jwt = syntheticJwt()
                    val email = "crumb-${UUID.randomUUID()}@example.com"
                    val breadcrumb =
                        Breadcrumb().apply {
                            message = "Called with Bearer $bearer by $email using $jwt"
                            setData("authorization", "Bearer $bearer")
                            setData("email", email)
                            setData("url", "https://api.example.com?user=$email&t=$jwt")
                            setData("method", "GET")
                        }

                    val scrubbed = assertNotNull(callback.execute(breadcrumb, Hint()))
                    assertEquals("Called with [REDACTED] by [REDACTED] using [REDACTED]", scrubbed.message)
                    assertFalse(scrubbed.data.containsKey("authorization"))
                    assertFalse(scrubbed.data.containsKey("email"))
                    assertEquals("https://api.example.com", scrubbed.data["url"])
                    assertEquals("GET", scrubbed.data["method"])
                }
            }
        } finally {
            Sentry.close()
        }
    }

    @Test
    fun `scrubSentryEvent redacts Basic auth, Array values, normalized sensitive keys, and long @-less strings`() {
        val secret = UUID.randomUUID().toString()
        val basicCredentials = Base64.getEncoder().encodeToString("user:$secret".toByteArray())
        val email = "array-${UUID.randomUUID()}@example.com"
        val largeAtLessPayload = "a.b_c+d%".repeat(12_500)
        val start = TimeSource.Monotonic.markNow()

        val event =
            SentryEvent().apply {
                message =
                    Message().apply {
                        formatted = "Header Basic $basicCredentials"
                        message = largeAtLessPayload
                    }
                setExtra("x-api-key", secret)
                setExtra("refresh_token", secret)
                setExtra("set-cookie", "sid=$secret")
                setExtra("items", arrayOf("Basic $basicCredentials", email, "safe"))
                setTag("x-csrf-token", secret)
                setTag("remote_addr", "198.51.100.3")
                setTag("status", "ok")
            }

        val scrubbed = scrubSentryEvent(event)
        val elapsed = start.elapsedNow()

        assertTrue(elapsed < 500.milliseconds, "Expected fast scrubbing of 100KB @-less string, took $elapsed")
        assertEquals("Header [REDACTED]", scrubbed.message?.formatted)
        assertEquals(largeAtLessPayload, scrubbed.message?.message)

        val extras = assertNotNull(scrubbed.extras)
        assertFalse(extras.containsKey("x-api-key"))
        assertFalse(extras.containsKey("refresh_token"))
        assertFalse(extras.containsKey("set-cookie"))
        assertEquals(listOf("[REDACTED]", "[REDACTED]", "safe"), extras["items"])

        val tags = assertNotNull(scrubbed.tags)
        assertFalse(tags.containsKey("x-csrf-token"))
        assertFalse(tags.containsKey("remote_addr"))
        assertEquals("ok", tags["status"])
    }

    @Test
    fun `scrubSentryBreadcrumb strips query and fragment from url data and normalized sensitive keys`() {
        val secret = UUID.randomUUID().toString()
        val breadcrumb =
            Breadcrumb().apply {
                message = "Proxy Basic $secret"
                setData("x-api-key", secret)
                setData("refresh_token", secret)
                setData("url", "https://api.example.com/reset#token=$secret")
            }

        val scrubbed = scrubSentryBreadcrumb(breadcrumb)

        assertEquals("Proxy [REDACTED]", scrubbed.message)
        assertFalse(scrubbed.data.containsKey("x-api-key"))
        assertFalse(scrubbed.data.containsKey("refresh_token"))
        assertEquals("https://api.example.com/reset", scrubbed.data["url"])
    }

    @Test
    fun `scrubSentryEvent clears user id, serverName, non-MDC contexts, and fleet or location keys`() {
        val sentinel = UUID.randomUUID().toString()
        val event =
            SentryEvent().apply {
                serverName = "eu-node-01"
                user = User().apply { id = "991" }
                contexts["telemetry"] =
                    mapOf(
                        "licensePlate" to "ABC-123",
                        "vehicleId" to "11",
                        "assignment_id" to "22",
                        "company-id" to "33",
                        "installationId" to sentinel,
                        "coordinates" to "47.4979,19.0402",
                        "batchSize" to 5,
                    )
                contexts["vehicleId"] = mapOf("id" to "11")
                setExtra("license_plate", "XYZ-999")
                setExtra("vehicleId", "11")
                setTag("companyId", "33")
                setTag("coordinates", "47.49,19.04")
                setTag("feature", "tracking")
            }

        val scrubbed = scrubSentryEvent(event)

        assertNull(scrubbed.serverName)
        assertNull(scrubbed.user?.id)
        assertFalse(scrubbed.contexts.containsKey("vehicleId"))
        assertEquals(mapOf("batchSize" to 5), scrubbed.contexts["telemetry"])
        val extras = assertNotNull(scrubbed.extras)
        assertFalse(extras.containsKey("license_plate"))
        assertFalse(extras.containsKey("vehicleId"))
        val tags = assertNotNull(scrubbed.tags)
        assertFalse(tags.containsKey("companyId"))
        assertFalse(tags.containsKey("coordinates"))
        assertEquals("tracking", tags["feature"])
    }

    private fun syntheticJwt(): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"EdDSA"}""".toByteArray())
        val payload = encoder.encodeToString("""{"sub":"${UUID.randomUUID()}"}""".toByteArray())
        val signature = encoder.encodeToString(UUID.randomUUID().toString().toByteArray())
        return "$header.$payload.$signature"
    }

    private fun testConfig(dsn: String) =
        AppConfig(
            database = AppConfig.Database(url = "unused", user = "unused", password = "unused"),
            jwt = AppConfig.Jwt(secret = "unused", issuer = "unused", audience = "unused"),
            security = AppConfig.Security(passwordPepper = "unused"),
            cors = AppConfig.Cors(),
            email = AppConfig.Email(),
            sentry = AppConfig.Sentry(dsn = dsn),
        )
}
