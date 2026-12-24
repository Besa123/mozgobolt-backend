/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationConstraints
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.deviceInstallation.routing.dto.response.DeviceInstallationResponseDto
import com.mozgobolt.feature.user.routing.postJson
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceInstallationRoutesTest {
    private class FakeDeviceInstallationService : DeviceInstallationService {
        var registerCallCount = 0
            private set
        var registerResult: AppResult<DeviceInstallation, DeviceInstallationError>? = null
        var unregisterCallCount = 0
            private set
        var lastUnregisterCall: Pair<Long, String>? = null
            private set
        var unregisterResult: AppResult<Unit, DeviceInstallationError> = AppResult.Success(Unit)
        var unregisterByIdCallCount = 0
            private set
        var lastUnregisterByIdCall: Pair<Long, Long>? = null
            private set
        var unregisterByIdResult: AppResult<Unit, DeviceInstallationError> = AppResult.Success(Unit)

        override suspend fun registerInstallation(
            userId: Long,
            installationId: String,
            platform: DevicePlatform,
        ): AppResult<DeviceInstallation, DeviceInstallationError> {
            registerCallCount++
            return registerResult
                ?: AppResult.Success(
                    DeviceInstallation(1, userId, installationId, platform, Instant.now(), Instant.now()),
                )
        }

        override suspend fun unregisterInstallation(
            userId: Long,
            installationId: String,
        ): AppResult<Unit, DeviceInstallationError> {
            unregisterCallCount++
            lastUnregisterCall = userId to installationId
            return unregisterResult
        }

        override suspend fun unregisterInstallationById(
            userId: Long,
            id: Long,
        ): AppResult<Unit, DeviceInstallationError> {
            unregisterByIdCallCount++
            lastUnregisterByIdCall = userId to id
            return unregisterByIdResult
        }

        override suspend fun sendPush(
            userId: Long,
            data: Map<String, String>,
        ) = Unit
    }

    @Test
    fun `registering a device installation with a valid body succeeds`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val response =
                postJson("/api/v1/device-installations", """{"installationId":"fcm-fid","platform":"ANDROID"}""") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, service.registerCallCount)
            assertEquals(
                DeviceInstallationResponseDto(id = 1, platform = "ANDROID"),
                Json.decodeFromString<DeviceInstallationResponseDto>(response.bodyAsText()),
            )
        }

    @Test
    fun `registering an installation owned by another user returns 409 Conflict`() =
        testApplication {
            configureTestEnvironment()
            val service =
                FakeDeviceInstallationService().apply {
                    registerResult = AppResult.Error(DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER)
                }
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 2)

            val response =
                postJson("/api/v1/device-installations", """{"installationId":"fcm-fid","platform":"ANDROID"}""") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals(
                "INSTALLATION_OWNED_BY_ANOTHER_USER",
                Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
            )
        }

    @Test
    fun `registering without authentication is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                postJson("/api/v1/device-installations", """{"installationId":"fcm-fid","platform":"ANDROID"}""")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, service.registerCallCount)
        }

    @Test
    fun `registering a blank installation id is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val response =
                postJson("/api/v1/device-installations", """{"installationId":"","platform":"ANDROID"}""") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.registerCallCount)
        }

    @Test
    fun `registering an installation id with NUL is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val response =
                postJson(
                    "/api/v1/device-installations",
                    """{"installationId":"fcm\u0000fid","platform":"ANDROID"}""",
                ) { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.registerCallCount)
        }

    @Test
    fun `registering with an unknown platform value is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val response =
                postJson(
                    "/api/v1/device-installations",
                    """{"installationId":"fcm-fid","platform":"WINDOWS_PHONE"}""",
                ) { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.registerCallCount)
        }

    private fun unregisterJson(installationId: String): String =
        JsonObject(mapOf("installationId" to JsonPrimitive(installationId))).toString()

    @Test
    fun `unregistering via body returns no content and forwards user and installation id`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val installationId = UUID.randomUUID().toString()

            val response =
                postJson("/api/v1/device-installations/unregister", unregisterJson(installationId)) {
                    bearerAuth(testAccessTokenFor(userId = 42))
                }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(1, service.unregisterCallCount)
            assertEquals(42L to installationId, service.lastUnregisterCall)
        }

    @Test
    fun `unregistering via body rejects invalid installation ids before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)
            val invalidIds =
                listOf(
                    "",
                    "   ",
                    "${UUID.randomUUID()}\u0000suffix",
                    "a".repeat(DeviceInstallationConstraints.INSTALLATION_ID_MAX_LENGTH + 1),
                )

            invalidIds.forEach { invalidId ->
                val response =
                    postJson("/api/v1/device-installations/unregister", unregisterJson(invalidId)) {
                        bearerAuth(token)
                    }

                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals("VALIDATION_FAILED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            }
            assertEquals(0, service.unregisterCallCount)
        }

    @Test
    fun `unregistering via body maps NOT_FOUND to a 404`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            service.unregisterResult = AppResult.Error(DeviceInstallationError.NOT_FOUND)
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val response =
                postJson("/api/v1/device-installations/unregister", unregisterJson(UUID.randomUUID().toString())) {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("NOT_FOUND", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(1, service.unregisterCallCount)
        }

    @Test
    fun `unregistering via body without authentication is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                postJson("/api/v1/device-installations/unregister", unregisterJson(UUID.randomUUID().toString()))

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, service.unregisterCallCount)
        }

    @Test
    fun `unregistering via body with an unknown role is forbidden`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "UNKNOWN_ROLE")

            val response =
                postJson("/api/v1/device-installations/unregister", unregisterJson(UUID.randomUUID().toString())) {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(0, service.unregisterCallCount)
        }

    @Test
    fun `unregistering by record id returns no content and forwards user and id`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.delete("/api/v1/device-installations/17") {
                    bearerAuth(testAccessTokenFor(userId = 42))
                }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(1, service.unregisterByIdCallCount)
            assertEquals(42L to 17L, service.lastUnregisterByIdCall)
        }

    @Test
    fun `unregistering by invalid record id returns INVALID_DEVICE_INSTALLATION_ID`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)
            val invalidIds = listOf("not-a-number", "0", "-1", UUID.randomUUID().toString())

            invalidIds.forEach { invalidId ->
                val response = client.delete("/api/v1/device-installations/$invalidId") { bearerAuth(token) }

                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals(
                    "INVALID_DEVICE_INSTALLATION_ID",
                    Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                )
            }
            assertEquals(0, service.unregisterByIdCallCount)
        }

    @Test
    fun `unregistering an unknown record id maps NOT_FOUND to a 404`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            service.unregisterByIdResult = AppResult.Error(DeviceInstallationError.NOT_FOUND)
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val response = client.delete("/api/v1/device-installations/99") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("NOT_FOUND", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(1, service.unregisterByIdCallCount)
        }

    @Test
    fun `unregistering by record id without authentication is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response = client.delete("/api/v1/device-installations/99")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, service.unregisterByIdCallCount)
        }

    @Test
    fun `registering a 4096-character installationId succeeds without 413 payload too large`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val maxInstallationId = "a".repeat(DeviceInstallationConstraints.INSTALLATION_ID_MAX_LENGTH)
            val body =
                JsonObject(
                    mapOf(
                        "installationId" to JsonPrimitive(maxInstallationId),
                        "platform" to JsonPrimitive("ANDROID"),
                    ),
                ).toString()

            val response = postJson("/api/v1/device-installations", body) { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, service.registerCallCount)
        }

    @Test
    fun `unverified buyer and vendor receive 403 EMAIL_NOT_VERIFIED on device installation routes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeDeviceInstallationService()
            application {
                installTestModules()
                routing { apiV1 { deviceInstallationRoutes(service, isUserEmailVerified = { false }) } }
            }

            listOf("BUYER", "VENDOR").forEach { role ->
                val token = testAccessTokenFor(userId = 1, role = role)
                val registerResponse =
                    postJson(
                        "/api/v1/device-installations",
                        """{"installationId":"fcm-fid","platform":"ANDROID"}""",
                    ) { bearerAuth(token) }
                val unregisterResponse =
                    postJson(
                        "/api/v1/device-installations/unregister",
                        """{"installationId":"fcm-fid"}""",
                    ) { bearerAuth(token) }
                val deleteResponse = client.delete("/api/v1/device-installations/1") { bearerAuth(token) }

                listOf(registerResponse, unregisterResponse, deleteResponse).forEach { response ->
                    assertEquals(HttpStatusCode.Forbidden, response.status)
                    assertEquals(
                        "EMAIL_NOT_VERIFIED",
                        Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                    )
                }
            }
            assertEquals(0, service.registerCallCount)
            assertEquals(0, service.unregisterCallCount)
            assertEquals(0, service.unregisterByIdCallCount)
        }
}
