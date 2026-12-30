/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.auth0.jwt.JWTVerifier
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.email.EmailService
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.push.PushNotificationSender
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.domain.security.PasswordBreachChecker
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.security.TotpSecretCipher
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.core.domain.validation.PasswordValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.plugin.RateLimitBackend
import com.mozgobolt.core.modules.plugin.SseConnectionLeaseStore
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.deviceInstallation.data.repository.DeviceInstallationRepositoryI
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityNotificationRepositoryI
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.savedLocation.data.repository.SavedLocationRepositoryI
import com.mozgobolt.feature.savedLocation.domain.SavedLocationRepository
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.resolve
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class FeatureDependencyInjectionTest {
    @Test
    fun `application dependency injection composes and resolves core and feature bindings`() =
        testApplication {
            environment {
                config =
                    MapApplicationConfig(
                        "ktor.environment" to "local",
                        "app.baseUrl" to "http://localhost:8080",
                        "app.database.url" to "jdbc:postgresql://localhost:5432/unused",
                        "app.database.user" to "unused",
                        "app.database.password" to "unused",
                        "app.jwt.secret" to "di-test-secret",
                        "app.jwt.issuer" to "di-test",
                        "app.jwt.audience" to "di-test",
                        "app.security.passwordPepper" to "di-test-pepper",
                        "app.security.shouldCheckPasswordBreach" to "false",
                        "app.cors.allowedHosts" to "",
                        "app.email.resendApiKey" to "",
                    )
            }
            application {
                configureDependencyInjection()

                assertIs<AppConfig>(dependencies.resolve<AppConfig>())
                assertIs<ApplicationLifecycleState>(dependencies.resolve<ApplicationLifecycleState>())
                assertIs<RateLimitBackend>(dependencies.resolve<RateLimitBackend>())
                assertIs<SseConnectionLeaseStore>(dependencies.resolve<SseConnectionLeaseStore>())
                assertIs<ApplicationBackgroundScope>(dependencies.resolve<ApplicationBackgroundScope>())
                assertIs<PasswordBreachChecker>(dependencies.resolve<PasswordBreachChecker>())
                assertEquals(
                    AppResult.Success(false),
                    runBlocking { dependencies.resolve<PasswordBreachChecker>().isCompromised("test-passphrase") },
                )
                assertIs<PasswordService>(dependencies.resolve<PasswordService>())
                assertIs<PasswordValidator>(dependencies.resolve<PasswordValidator>())
                assertIs<EmailValidator>(dependencies.resolve<EmailValidator>())
                assertIs<TokenManager>(dependencies.resolve<TokenManager>())
                assertIs<JWTVerifier>(dependencies.resolve<JWTVerifier>())
                assertIs<DpopReplayCache>(dependencies.resolve<DpopReplayCache>())
                assertIs<DpopVerifier>(dependencies.resolve<DpopVerifier>())
                val totpCipher = assertIs<TotpSecretCipher>(dependencies.resolve<TotpSecretCipher>())
                val ephemeralTotpSecret = "TOTP-${UUID.randomUUID()}"
                assertEquals(
                    ephemeralTotpSecret,
                    totpCipher.decrypt(userId = 42L, ciphertext = totpCipher.encrypt(42L, ephemeralTotpSecret)),
                )
                assertIs<PaginationCursorCodec>(dependencies.resolve<PaginationCursorCodec>())
                assertIs<EmailService>(dependencies.resolve<EmailService>())
                assertIs<ImageStorage>(dependencies.resolve<ImageStorage>())
                assertIs<MediaDeletionOutboxRepository>(dependencies.resolve<MediaDeletionOutboxRepository>())
                assertIs<ImageSanitizer>(dependencies.resolve<ImageSanitizer>())
                assertIs<VirusScanner>(dependencies.resolve<VirusScanner>())
                assertIs<PushNotificationSender>(dependencies.resolve<PushNotificationSender>())
                assertIs<MessageRelay>(dependencies.resolve<MessageRelay>())
                assertIs<UserRepositoryI>(dependencies.resolve<UserRepository>())
                assertIs<CompanyRepositoryI>(dependencies.resolve<CompanyRepository>())
                assertIs<CompanyMembershipRepositoryI>(dependencies.resolve<CompanyMembershipRepository>())
                assertIs<CompanyFavoriteRepositoryI>(dependencies.resolve<CompanyFavoriteRepository>())
                assertIs<DeviceInstallationRepositoryI>(dependencies.resolve<DeviceInstallationRepository>())
                assertIs<ProximityNotificationRepositoryI>(dependencies.resolve<ProximityNotificationRepository>())
                assertIs<SavedLocationRepositoryI>(dependencies.resolve<SavedLocationRepository>())
                assertIs<VehicleRepositoryI>(dependencies.resolve<VehicleRepository>())
                assertIs<VehicleAssignmentRepositoryI>(dependencies.resolve<VehicleAssignmentRepository>())
            }
        }

    @Test
    fun `staging and unknown environments fail closed if objectStorage or clamAv is disabled`() {
        val secretA = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secretB = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secretC = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secretD = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secretE = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secretF = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secretG = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val keyPair = com.mozgobolt.core.data.security.Ed25519KeyCodec.generateKeyPair()
        val priv = com.mozgobolt.core.data.security.Ed25519KeyCodec.encodePrivateKeyBase64(keyPair.private)
        val pub = com.mozgobolt.core.data.security.Ed25519KeyCodec.encodePublicKeyBase64(keyPair.public)

        listOf("staging", "prodction").forEach { env ->
            assertFailsWith<IllegalArgumentException> {
                testApplication {
                    environment {
                        config =
                            MapApplicationConfig(
                                "ktor.environment" to env,
                                "app.baseUrl" to "https://api.example.com",
                                "app.database.url" to "jdbc:postgresql://localhost:5432/app?sslmode=verify-full",
                                "app.database.user" to "app",
                                "app.database.password" to secretA,
                                "app.database.migrationUser" to "migrator",
                                "app.database.migrationPassword" to secretB,
                                "app.jwt.keyId" to "v1",
                                "app.jwt.privateKey" to priv,
                                "app.jwt.publicKey" to pub,
                                "app.jwt.issuer" to "https://api.example.com",
                                "app.jwt.audience" to "mozgobolt",
                                "app.security.passwordPepper" to secretC,
                                "app.security.emailOutboxKey" to secretD,
                                "app.security.tokenHmacKey" to secretE,
                                "app.security.auditIpHmacKey" to secretF,
                                "app.security.idempotencyHmacKey" to secretG,
                                "app.security.paginationCursorKey" to "${UUID.randomUUID()}-${UUID.randomUUID()}",
                                "app.security.liveVehicleAliasKey" to "${UUID.randomUUID()}-${UUID.randomUUID()}",
                                "app.security.trustedProxies" to "10.0.0.0/8",
                                "app.cors.allowedHosts" to "app.example.com",
                                "app.email.fromAddress" to "noreply@api.example.com",
                                "app.clamAv.enabled" to "true",
                                "app.objectStorage.enabled" to "false",
                            )
                    }
                    application { configureDependencyInjection() }
                    startApplication()
                }
            }
        }
    }

    @Test
    fun `missing ktor environment in configuration fails closed as UNKNOWN`() {
        assertFailsWith<IllegalArgumentException> {
            testApplication {
                environment {
                    config =
                        MapApplicationConfig(
                            "app.baseUrl" to "http://localhost:8080",
                            "app.database.url" to "jdbc:postgresql://localhost:5432/unused",
                            "app.database.user" to "unused",
                            "app.database.password" to "unused",
                            "app.jwt.secret" to UUID.randomUUID().toString(),
                            "app.jwt.issuer" to "di-test",
                            "app.jwt.audience" to "di-test",
                            "app.security.passwordPepper" to UUID.randomUUID().toString(),
                        )
                }
                application { configureDependencyInjection() }
                startApplication()
            }
        }
    }
}
