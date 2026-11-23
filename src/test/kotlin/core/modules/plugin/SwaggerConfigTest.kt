/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class SwaggerConfigTest {
    @Test
    fun `swagger-ui and openapi json return 404 in production`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "production")
            }
            application { configureSwagger() }

            assertEquals(HttpStatusCode.NotFound, client.get("/swagger-ui").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/openapi.json").status)
        }

    @Test
    fun `swagger-ui and openapi json are served in local environment`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application { configureSwagger() }

            assertEquals(HttpStatusCode.OK, client.get("/swagger-ui").status)
            assertEquals(HttpStatusCode.OK, client.get("/openapi.json").status)
        }
}
