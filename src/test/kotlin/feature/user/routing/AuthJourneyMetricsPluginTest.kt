/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.feature.user.service.MicrometerAuthJourneyMetrics
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlin.test.Test
import kotlin.test.assertEquals

class AuthJourneyMetricsPluginTest {
    @Test
    fun `records success and error outcomes only for the configured auth journey prefix`() =
        testApplication {
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerAuthJourneyMetrics(registry)
            application {
                install(AuthJourneyMetricsPlugin) {
                    this.metrics = metrics
                    this.pathPrefix = "/auth-test/"
                }
                routing {
                    get("/auth-test/ok") { call.respondText("ok") }
                    get("/auth-test/fail") {
                        call.respondText("boom", status = HttpStatusCode.InternalServerError)
                    }
                    get("/other") { call.respondText("not the journey") }
                }
            }

            client.get("/auth-test/ok")
            client.get("/auth-test/fail")
            client.get("/auth-test/does-not-exist")
            client.get("/other")

            val success =
                registry.get("mozgobolt.auth.journey.requests").tag("result", "success").counter()
            val error =
                registry.get("mozgobolt.auth.journey.requests").tag("result", "error").counter()
            assertEquals(1.0, success.count())
            assertEquals(1.0, error.count())
        }
}
