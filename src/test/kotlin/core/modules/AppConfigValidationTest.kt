/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import com.mozgobolt.core.data.security.Ed25519KeyCodec
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AppConfigValidationTest {
    private val secureRandom = SecureRandom()

    private fun newSecret(): String = "${UUID.randomUUID()}-${UUID.randomUUID()}"

    private fun newSecretOfBytes(byteLength: Int): String {
        val raw = ByteArray(byteLength)
        secureRandom.nextBytes(raw)
        return Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(raw)
            .take(byteLength)
    }

    private fun newEncodedKeyPair(): Pair<String, String> {
        val keyPair = Ed25519KeyCodec.generateKeyPair()
        return Ed25519KeyCodec.encodePrivateKeyBase64(keyPair.private) to
            Ed25519KeyCodec.encodePublicKeyBase64(keyPair.public)
    }

    private fun validProdConfig(
        jwtKeyPair: Pair<String, String> = newEncodedKeyPair(),
        jwtKeyId: String = "v1",
        jwtVerificationPublicKeys: String = "",
        jwtSecret: String = "",
        passwordPepper: String = newSecret(),
        isDpopRequired: Boolean = false,
        emailOutboxKeyId: String = "v1",
        emailOutboxKey: String = newSecret(),
        emailOutboxPreviousKeys: String = "",
        totpEncryptionKeyId: String = "v1",
        totpEncryptionKey: String = newSecret(),
        totpEncryptionPreviousKeys: String = "",
        tokenHmacKey: String = newSecret(),
        tokenHmacPreviousKeys: String = "",
        auditIpHmacKey: String = newSecret(),
        idempotencyHmacKey: String = newSecret(),
        paginationCursorKey: String = newSecret(),
        liveVehicleAliasKey: String = newSecret(),
        trustedProxies: String = "10.0.0.0/8",
        rateLimitHmacKey: String = "",
        redisUrl: String = "",
        metrics: AppConfig.Metrics = AppConfig.Metrics(),
        baseUrl: String = "https://api.example.com",
        emailFromAddress: String = "noreply@api.example.com",
        corsAllowedHosts: String = "app.example.com",
        objectStorage: AppConfig.ObjectStorage =
            AppConfig.ObjectStorage(
                enabled = true,
                endpoint = "https://s3.example.com",
                bucket = "media-bucket",
                accessKeyId = newSecret(),
                secretAccessKey = newSecret(),
                region = "eu-central-1",
            ),
        sentry: AppConfig.Sentry = AppConfig.Sentry(),
        databaseUrl: String = "jdbc:postgresql://localhost:5432/app?sslmode=verify-full",
        databaseDirectUrl: String = "",
        migrationUser: String = "flyway_migrator",
        migrationPassword: String = newSecret(),
        statementTimeoutMs: Int = 15_000,
        lockTimeoutMs: Int = 3_000,
        idleInTransactionTimeoutMs: Int = 30_000,
        transactionTimeoutMs: Int = 60_000,
        retention: AppConfig.Retention = AppConfig.Retention(),
        legal: AppConfig.Legal = validProdLegal(),
    ): AppConfig =
        AppConfig(
            baseUrl = baseUrl,
            database =
                AppConfig.Database(
                    url = databaseUrl,
                    user = "app",
                    password = newSecret(),
                    directUrl = databaseDirectUrl,
                    migrationUser = migrationUser,
                    migrationPassword = migrationPassword,
                    statementTimeoutMs = statementTimeoutMs,
                    lockTimeoutMs = lockTimeoutMs,
                    idleInTransactionTimeoutMs = idleInTransactionTimeoutMs,
                    transactionTimeoutMs = transactionTimeoutMs,
                ),
            jwt =
                AppConfig.Jwt(
                    keyId = jwtKeyId,
                    privateKey = jwtKeyPair.first,
                    publicKey = jwtKeyPair.second,
                    verificationPublicKeys = jwtVerificationPublicKeys,
                    secret = jwtSecret,
                    issuer = "https://api.example.com",
                    audience = "mozgobolt",
                ),
            security =
                AppConfig.Security(
                    passwordPepper = passwordPepper,
                    shouldCheckPasswordBreach = true,
                    isDpopRequired = isDpopRequired,
                    emailOutboxKeyId = emailOutboxKeyId,
                    emailOutboxKey = emailOutboxKey,
                    emailOutboxPreviousKeys = emailOutboxPreviousKeys,
                    totpEncryptionKeyId = totpEncryptionKeyId,
                    totpEncryptionKey = totpEncryptionKey,
                    totpEncryptionPreviousKeys = totpEncryptionPreviousKeys,
                    tokenHmacKey = tokenHmacKey,
                    tokenHmacPreviousKeys = tokenHmacPreviousKeys,
                    auditIpHmacKey = auditIpHmacKey,
                    rateLimitHmacKey = rateLimitHmacKey,
                    idempotencyHmacKey = idempotencyHmacKey,
                    paginationCursorKey = paginationCursorKey,
                    liveVehicleAliasKey = liveVehicleAliasKey,
                    trustedProxies = trustedProxies,
                ),
            cors = AppConfig.Cors(allowedHosts = corsAllowedHosts),
            email = AppConfig.Email(fromAddress = emailFromAddress),
            clamAv = AppConfig.ClamAv(enabled = true),
            objectStorage = objectStorage,
            sentry = sentry,
            redis = AppConfig.Redis(url = redisUrl),
            metrics = metrics,
            retention = retention,
            legal = legal,
        )

    private fun validProdLegal(): AppConfig.Legal =
        AppConfig.Legal(
            providerName = "Example Marketplace Kft.",
            seatAddress = "1051 Budapest, Sample utca 1.",
            contactEmail = "legal@example.com",
            registrationCourt = "Fővárosi Törvényszék Cégbírósága",
            registrationNumber = "01-09-000000",
            taxNumber = "12345678-2-41",
            hostingProviderName = "EEA Cloud Host",
            hostingProviderAddress = "Frankfurt am Main, Germany",
            hostingProviderEmail = "abuse@host.example.com",
            dsaAuthorityContactEmail = "dsa-authority@example.com",
            dsaUserContactEmail = "dsa-support@example.com",
            dsaUserContactUrl = "https://example.com/dsa-contact",
            dsaAcceptedLanguages = "hu,en",
        )

    @Test
    fun `production accepts distinct secrets and matching Ed25519 JWT keys`() {
        validProdConfig().validateForEnvironment("production")
    }

    @Test
    fun `production rejects blank trustedProxies to prevent proxy IP rate-limit collapse`() {
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(trustedProxies = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(trustedProxies = " , ").validateForEnvironment("production")
        }
    }

    @Test
    fun `production rejects blank, malformed, or mismatched Ed25519 JWT keys`() {
        val kp1 = newEncodedKeyPair()
        val kp2 = newEncodedKeyPair()

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyId = "   ").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyId = " v1").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyId = "v1 ").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyPair = "" to kp1.second).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyPair = kp1.first to "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyPair = "not-base64!" to kp1.second).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyPair = kp1.first to "not-base64!").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyPair = kp1.first to kp2.second).validateForEnvironment("production")
        }
    }

    @Test
    fun `production accepts PEM Ed25519 keys and valid verificationPublicKeys and rejects invalid sets`() {
        val kp1 = newEncodedKeyPair()
        val kp2 = newEncodedKeyPair()
        val pemPrivate = "-----BEGIN PRIVATE KEY-----\n${kp2.first}\n-----END PRIVATE KEY-----"
        val pemPublic = "-----BEGIN PUBLIC KEY-----\n${kp2.second}\n-----END PUBLIC KEY-----"

        validProdConfig(
            jwtKeyPair = pemPrivate to pemPublic,
            jwtKeyId = "v2",
            jwtVerificationPublicKeys = "v1=${kp1.second}",
        ).validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                jwtKeyPair = kp2,
                jwtKeyId = "v2",
                jwtVerificationPublicKeys = "v1=invalid-key",
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                jwtKeyPair = kp2,
                jwtKeyId = "v2",
                jwtVerificationPublicKeys = "v1=${kp1.second},v1=${kp1.second}",
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                jwtKeyPair = kp2,
                jwtKeyId = "v2",
                jwtVerificationPublicKeys = "v2=${kp1.second}",
            ).validateForEnvironment("production")
        }
    }

    @Test
    fun `non-production allows blank Ed25519 JWT keys`() {
        validProdConfig(jwtKeyPair = "" to "", jwtSecret = newSecret()).validateForEnvironment("local")
    }

    @Test
    fun `production rejects blank or duplicate emailOutboxKey, tokenHmacKey, and idempotencyHmacKey`() {
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxKey = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacKey = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(idempotencyHmacKey = "").validateForEnvironment("production")
        }
        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = shared, emailOutboxKey = shared).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = shared, tokenHmacKey = shared).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = shared, idempotencyHmacKey = shared).validateForEnvironment("production")
        }
        val kp1 = newEncodedKeyPair()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(jwtKeyPair = kp1, passwordPepper = kp1.first).validateForEnvironment("production")
        }
    }

    @Test
    fun `production validates emailOutboxKeyId and emailOutboxPreviousKeys`() {
        val prev1 = newSecret()
        val prev2 = newSecret()
        validProdConfig(
            emailOutboxKeyId = "v3",
            emailOutboxPreviousKeys = "v1=$prev1, v2=$prev2",
        ).validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxKeyId = "  ").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxKeyId = " v1").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxKeyId = "v1:2").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxPreviousKeys = "v1").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxPreviousKeys = "v1=too-short").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                emailOutboxKeyId = "v3",
                emailOutboxPreviousKeys = "v1=$prev1,v1=$prev2",
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                emailOutboxKeyId = "v1",
                emailOutboxPreviousKeys = "v1=$prev1",
            ).validateForEnvironment("production")
        }
    }

    @Test
    fun `production rejects whitespace-only secrets padded to 32 bytes`() {
        val whitespaceSecret = " ".repeat(32)
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = whitespaceSecret).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxKey = whitespaceSecret).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacKey = whitespaceSecret).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(idempotencyHmacKey = whitespaceSecret).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(redisUrl = "rediss://localhost:6379", rateLimitHmacKey = whitespaceSecret)
                .validateForEnvironment("production")
        }
    }

    @Test
    fun `production requires rediss TLS url and distinct rateLimitHmacKey when Redis is enabled`() {
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(redisUrl = "redis://localhost:6379", rateLimitHmacKey = newSecret())
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(redisUrl = "rediss://", rateLimitHmacKey = newSecret())
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(redisUrl = "rediss://localhost:6379?verifyPeer=false", rateLimitHmacKey = newSecret())
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(redisUrl = "rediss://localhost:6379?verifyPeer=NONE", rateLimitHmacKey = newSecret())
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(redisUrl = "rediss://localhost:6379", rateLimitHmacKey = "")
                .validateForEnvironment("production")
        }
        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                redisUrl = "rediss://localhost:6379",
                passwordPepper = shared,
                rateLimitHmacKey = shared,
            ).validateForEnvironment("production")
        }
        validProdConfig(redisUrl = "rediss://localhost:6379", rateLimitHmacKey = newSecret())
            .validateForEnvironment("production")
    }

    @Test
    fun `production and staging reject disabled objectStorage and unknown environment strings fail closed`() {
        listOf("production", "prod", "staging").forEach { env ->
            validProdConfig().validateForEnvironment(env)
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(objectStorage = AppConfig.ObjectStorage(enabled = false))
                    .validateForEnvironment(env)
            }
        }

        listOf("local", "dev", "development", "test").forEach { env ->
            validProdConfig(
                objectStorage = AppConfig.ObjectStorage(enabled = false),
                jwtKeyPair = "" to "",
                jwtSecret = newSecret(),
            ).validateForEnvironment(env)
        }

        listOf("", "   ", "prodction", "qa").forEach { unknownEnv ->
            assertFailsWith<IllegalArgumentException> {
                validProdConfig().validateForEnvironment(unknownEnv)
            }
        }
    }

    @Test
    fun `production requires strict HTTPS endpoint and credentials when objectStorage is enabled`() {
        validProdConfig(
            objectStorage =
                AppConfig.ObjectStorage(
                    enabled = true,
                    endpoint = "https://s3.example.com",
                    bucket = "media-bucket",
                    accessKeyId = newSecret(),
                    secretAccessKey = newSecret(),
                    region = "eu-central-1",
                ),
        ).validateForEnvironment("production")

        val validCreds =
            AppConfig.ObjectStorage(
                enabled = true,
                endpoint = "https://s3.example.com",
                bucket = "media-bucket",
                accessKeyId = newSecret(),
                secretAccessKey = newSecret(),
                region = "eu-central-1",
            )
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(endpoint = "http://s3.example.com"))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(endpoint = "https://user:pass@s3.example.com"))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(endpoint = "https://s3.example.com?x=1"))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(endpoint = "https://s3.example.com#frag"))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(bucket = " "))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(accessKeyId = ""))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(secretAccessKey = ""))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(apiCallTimeoutMs = 0L))
                .validateForEnvironment("local")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(objectStorage = validCreds.copy(apiCallAttemptTimeoutMs = 0L))
                .validateForEnvironment("local")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                objectStorage = validCreds.copy(apiCallTimeoutMs = 1_000L, apiCallAttemptTimeoutMs = 2_000L),
            ).validateForEnvironment("local")
        }
    }

    @Test
    fun `production requires non-placeholder first-party email fromAddress and non-blank cors allowedHosts`() {
        validProdConfig(
            baseUrl = "https://api.example.com",
            emailFromAddress = "support@api.example.com",
        ).validateForEnvironment("production")
        validProdConfig(
            baseUrl = "https://api.example.com",
            emailFromAddress = "support@example.com",
        ).validateForEnvironment("production")
        validProdConfig(
            baseUrl = "https://example.com",
            emailFromAddress = "support@mail.example.com",
        ).validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailFromAddress = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailFromAddress = "noreply@example.com").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailFromAddress = "not-an-email").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                baseUrl = "https://api.example.com",
                emailFromAddress = "support@otherdomain.com",
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                baseUrl = "https://api.example.com",
                emailFromAddress = "support@mail.example.com",
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(corsAllowedHosts = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(corsAllowedHosts = " , ").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(corsAllowedHosts = "*").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(corsAllowedHosts = "https://example.com").validateForEnvironment("production")
        }
    }

    @Test
    fun `database timeout fields must be positive in every environment`() {
        listOf("local", "production").forEach { env ->
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(statementTimeoutMs = 0).validateForEnvironment(env)
            }
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(lockTimeoutMs = -1).validateForEnvironment(env)
            }
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(idleInTransactionTimeoutMs = 0).validateForEnvironment(env)
            }
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(transactionTimeoutMs = -5).validateForEnvironment(env)
            }
        }
    }

    @Test
    fun `migration credentials must be paired in local and distinct from runtime user in production`() {
        validProdConfig(migrationUser = "", migrationPassword = "").validateForEnvironment("local")
        validProdConfig(migrationUser = "flyway_migrator", migrationPassword = newSecret())
            .validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(migrationUser = "flyway_migrator", migrationPassword = "")
                .validateForEnvironment("local")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(migrationUser = "", migrationPassword = newSecret())
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(migrationUser = "", migrationPassword = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(migrationUser = "app", migrationPassword = newSecret())
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(migrationUser = " APP ", migrationPassword = newSecret())
                .validateForEnvironment("production")
        }
    }

    @Test
    fun `retention day settings must be positive in every environment`() {
        listOf("local", "production").forEach { env ->
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(retention = AppConfig.Retention(syncEventsRetentionDays = 0))
                    .validateForEnvironment(env)
            }
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(retention = AppConfig.Retention(proximityNotificationsRetentionDays = -1))
                    .validateForEnvironment(env)
            }
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(retention = AppConfig.Retention(securityAuditLogRetentionDays = 0))
                    .validateForEnvironment(env)
            }
        }
    }

    @Test
    fun `production requires sslmode=verify-full on url and directUrl when set`() {
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(databaseUrl = "jdbc:postgresql://localhost:5432/app")
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(databaseUrl = "jdbc:postgresql://localhost:5432/app?sslmode=require")
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(databaseUrl = "jdbc:postgresql://localhost:5432/app?sslmode=verify-full&sslmode=disable")
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(databaseDirectUrl = "jdbc:postgresql://localhost:5432/app?sslmode=verify-ca")
                .validateForEnvironment("production")
        }

        validProdConfig(
            databaseUrl = "jdbc:postgresql://pooler.internal:6432/app?ApplicationName=api&SSLMODE=VERIFY-FULL",
            databaseDirectUrl = "jdbc:postgresql://primary.internal:5432/app?sslmode=verify-full&connectTimeout=5",
        ).validateForEnvironment("production")
    }

    @Test
    fun `non-production allows database urls without sslmode=verify-full`() {
        validProdConfig(
            databaseUrl = "jdbc:postgresql://localhost:5432/app",
            databaseDirectUrl = "jdbc:postgresql://localhost:5432/app?sslmode=disable",
        ).validateForEnvironment("local")
    }

    @Test
    fun `production validates METRICS_AUTH_TOKEN only when metrics are enabled`() {
        validProdConfig(metrics = AppConfig.Metrics(enabled = false, authToken = ""))
            .validateForEnvironment("production")
        validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = newSecret()))
            .validateForEnvironment("production")
        validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = ""))
            .validateForEnvironment("local")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = ""))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = "too-short"))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = " ".repeat(32)))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = " ${newSecret()}"))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = "${newSecret()} "))
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                metrics =
                    AppConfig.Metrics(
                        enabled = true,
                        authToken = "${newSecretOfBytes(16)} ${newSecretOfBytes(16)}",
                    ),
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                metrics =
                    AppConfig.Metrics(
                        enabled = true,
                        authToken = "${newSecretOfBytes(16)}\t${newSecretOfBytes(16)}",
                    ),
            ).validateForEnvironment("production")
        }

        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                passwordPepper = shared,
                metrics = AppConfig.Metrics(enabled = true, authToken = shared),
            ).validateForEnvironment("production")
        }
    }

    @Test
    fun `production enforces exact 32-byte minimum length boundary on production secrets`() {
        val secret31Bytes = newSecretOfBytes(31)
        val secret32Bytes = newSecretOfBytes(32)
        assertEquals(31, secret31Bytes.encodeToByteArray().size)
        assertEquals(32, secret32Bytes.encodeToByteArray().size)

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = secret31Bytes).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(metrics = AppConfig.Metrics(enabled = true, authToken = secret31Bytes))
                .validateForEnvironment("production")
        }

        validProdConfig(
            passwordPepper = secret32Bytes,
            metrics = AppConfig.Metrics(enabled = true, authToken = newSecretOfBytes(32)),
        ).validateForEnvironment("production")
    }

    @Test
    fun `effective database helpers fall back to primary fields when blank`() {
        val primarySecret = newSecret()
        val fallback =
            AppConfig.Database(
                url = "jdbc:postgresql://pooler:6432/app",
                user = "app_user",
                password = primarySecret,
            )
        assertEquals("jdbc:postgresql://pooler:6432/app", fallback.effectiveDirectUrl())
        assertEquals("app_user", fallback.effectiveMigrationUser())
        assertEquals(primarySecret, fallback.effectiveMigrationPassword())

        val migrationSecret = newSecret()
        val overridden =
            fallback.copy(
                directUrl = "jdbc:postgresql://primary:5432/app",
                migrationUser = "migrator",
                migrationPassword = migrationSecret,
            )
        assertEquals("jdbc:postgresql://primary:5432/app", overridden.effectiveDirectUrl())
        assertEquals("migrator", overridden.effectiveMigrationUser())
        assertEquals(migrationSecret, overridden.effectiveMigrationPassword())
    }

    @Test
    fun `production requires strong distinct paginationCursorKey`() {
        validProdConfig(paginationCursorKey = newSecret()).validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(paginationCursorKey = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(paginationCursorKey = newSecretOfBytes(31)).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(paginationCursorKey = " ".repeat(32)).validateForEnvironment("production")
        }
        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacKey = shared, paginationCursorKey = shared)
                .validateForEnvironment("production")
        }
    }

    @Test
    fun `ClamAV timeout must be a positive duration that fits an Int in every environment`() {
        val baseConfig = validProdConfig()
        listOf("local", "production").forEach { env ->
            listOf(0L, -1L, Int.MAX_VALUE.toLong() + 1).forEach { timeoutMs ->
                assertFailsWith<IllegalArgumentException> {
                    baseConfig
                        .copy(clamAv = AppConfig.ClamAv(enabled = true, timeoutMs = timeoutMs))
                        .validateForEnvironment(env)
                }
            }
            listOf(1L, Int.MAX_VALUE.toLong()).forEach { timeoutMs ->
                baseConfig
                    .copy(clamAv = AppConfig.ClamAv(enabled = true, timeoutMs = timeoutMs))
                    .validateForEnvironment(env)
            }
        }
    }

    @Test
    fun `production validates tokenHmacPreviousKeys and parses comma-separated rotation keys`() {
        val prev1 = newSecret()
        val prev2 = newSecret()
        val valid = validProdConfig(tokenHmacPreviousKeys = " $prev1 , $prev2 , $prev1 ")
        valid.validateForEnvironment("production")
        assertEquals(listOf(prev1, prev2), valid.security.parsedTokenHmacPreviousKeys())

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacPreviousKeys = "$prev1, ,$prev2").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacPreviousKeys = "too-short").validateForEnvironment("production")
        }

        val fiveKeys = (1..5).joinToString(",") { newSecret() }
        validProdConfig(tokenHmacPreviousKeys = fiveKeys).validateForEnvironment("production")

        val sixKeys = (1..6).joinToString(",") { newSecret() }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacPreviousKeys = sixKeys).validateForEnvironment("production")
        }

        // Staged rotation: active TOKEN_HMAC_KEY also appearing in TOKEN_HMAC_PREVIOUS_KEYS is allowed.
        val activeKey = newSecret()
        validProdConfig(tokenHmacKey = activeKey, tokenHmacPreviousKeys = "$activeKey,$prev1")
            .validateForEnvironment("production")

        // Cross-secret reuse: previous key matching another secret (e.g., passwordPepper or auditIpHmacKey) fails.
        val pepper = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = pepper, tokenHmacPreviousKeys = "$prev1,$pepper")
                .validateForEnvironment("production")
        }
        val auditKey = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(auditIpHmacKey = auditKey, tokenHmacPreviousKeys = auditKey)
                .validateForEnvironment("production")
        }
    }

    @Test
    fun `production requires strong distinct auditIpHmacKey`() {
        validProdConfig(auditIpHmacKey = newSecret()).validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(auditIpHmacKey = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(auditIpHmacKey = newSecretOfBytes(31)).validateForEnvironment("production")
        }
        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacKey = shared, auditIpHmacKey = shared).validateForEnvironment("production")
        }
    }

    @Test
    fun `production requires strong distinct liveVehicleAliasKey`() {
        validProdConfig(liveVehicleAliasKey = newSecret()).validateForEnvironment("production")

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(liveVehicleAliasKey = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(liveVehicleAliasKey = newSecretOfBytes(31)).validateForEnvironment("production")
        }
        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(tokenHmacKey = shared, liveVehicleAliasKey = shared).validateForEnvironment("production")
        }
    }

    @Test
    fun `production requires EEA objectStorage region and EEA sentry DSN when configured`() {
        listOf("eu-central-1", "eu-west-1", "weur", "eeur", " EU-North-1 ").forEach { region ->
            validProdConfig(
                objectStorage =
                    AppConfig.ObjectStorage(
                        enabled = true,
                        endpoint = "https://s3.example.com",
                        bucket = "media-bucket",
                        accessKeyId = newSecret(),
                        secretAccessKey = newSecret(),
                        region = region,
                    ),
            ).validateForEnvironment("production")
        }

        listOf("auto", "us-east-1", "ap-south-1", "", "   ").forEach { nonEeaRegion ->
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(
                    objectStorage =
                        AppConfig.ObjectStorage(
                            enabled = true,
                            endpoint = "https://s3.example.com",
                            bucket = "media-bucket",
                            accessKeyId = newSecret(),
                            secretAccessKey = newSecret(),
                            region = nonEeaRegion,
                        ),
                ).validateForEnvironment("production")
            }
        }

        listOf(
            "",
            "https://public@o0.ingest.de.sentry.io/123",
            "https://public@o0.ingest.eu.sentry.io/123",
            "https://public@eu.sentry.io/123",
        ).forEach { eeaDsn ->
            validProdConfig(sentry = AppConfig.Sentry(dsn = eeaDsn)).validateForEnvironment("production")
        }

        listOf(
            "https://public@o0.ingest.us.sentry.io/123",
            "https://public@o0.ingest.sentry.io/123",
            "https://public@evil.eu.example.org/123",
            "https://public@o0.ingest.de.sentry.io.evil.org/123",
            "http://public@o0.ingest.de.sentry.io/123",
            "not a uri",
        ).forEach { invalidDsn ->
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(sentry = AppConfig.Sentry(dsn = invalidDsn)).validateForEnvironment("production")
            }
        }

        validProdConfig(sentry = AppConfig.Sentry(dsn = "https://public@o0.ingest.us.sentry.io/123"))
            .validateForEnvironment("local")
    }

    @Test
    fun `retention windows validate positive bounds and EDPB 180-day access-log cap`() {
        val baseConfig = validProdConfig()
        listOf("local", "production").forEach { env ->
            listOf(0, -1).forEach { invalid ->
                assertFailsWith<IllegalArgumentException> {
                    baseConfig
                        .copy(retention = AppConfig.Retention(vehicleLocationsRetentionHours = invalid))
                        .validateForEnvironment(env)
                }
                assertFailsWith<IllegalArgumentException> {
                    baseConfig
                        .copy(retention = AppConfig.Retention(deviceInstallationIdleDays = invalid))
                        .validateForEnvironment(env)
                }
                assertFailsWith<IllegalArgumentException> {
                    baseConfig
                        .copy(retention = AppConfig.Retention(vehicleAccessAuditLogRetentionDays = invalid))
                        .validateForEnvironment(env)
                }
            }
            assertFailsWith<IllegalArgumentException> {
                baseConfig
                    .copy(retention = AppConfig.Retention(vehicleAccessAuditLogRetentionDays = 181))
                    .validateForEnvironment(env)
            }
            listOf(1, 180).forEach { validAccessDays ->
                baseConfig
                    .copy(
                        retention =
                            AppConfig.Retention(
                                vehicleLocationsRetentionHours = 72,
                                vehicleAccessAuditLogRetentionDays = validAccessDays,
                                deviceInstallationIdleDays = 90,
                            ),
                    ).validateForEnvironment(env)
            }
        }
    }

    @Test
    fun `production rejects blank, short, whitespace, or duplicate totpEncryptionKey`() {
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionKey = "").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionKey = newSecretOfBytes(31)).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionKey = " ".repeat(32)).validateForEnvironment("production")
        }
        val shared = newSecret()
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(passwordPepper = shared, totpEncryptionKey = shared)
                .validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(emailOutboxKey = shared, totpEncryptionKey = shared)
                .validateForEnvironment("production")
        }
    }

    @Test
    fun `production validates totpEncryptionKeyId and totpEncryptionPreviousKeys`() {
        val prev1 = newSecret()
        val prev2 = newSecret()
        val valid =
            validProdConfig(
                totpEncryptionKeyId = "v3",
                totpEncryptionPreviousKeys = "v1=$prev1, v2=$prev2",
            )
        valid.validateForEnvironment("production")
        assertEquals(mapOf("v1" to prev1, "v2" to prev2), valid.security.parsedTotpPreviousKeys())

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionKeyId = "  ").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionKeyId = " v1").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionKeyId = "v1:2").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionPreviousKeys = "v1").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(totpEncryptionPreviousKeys = "v1=too-short").validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                totpEncryptionKeyId = "v3",
                totpEncryptionPreviousKeys = "v1=$prev1,v1=$prev2",
            ).validateForEnvironment("production")
        }
        assertFailsWith<IllegalArgumentException> {
            validProdConfig(
                totpEncryptionKeyId = "v1",
                totpEncryptionPreviousKeys = "v1=$prev1",
            ).validateForEnvironment("production")
        }
    }

    @Test
    fun `application conf exposes retention and legal env var overrides`() {
        val hoconText =
            requireNotNull(this::class.java.classLoader.getResource("application.conf")) {
                "application.conf resource missing"
            }.readText()

        assertEquals(true, "DPOP_REQUIRED" in hoconText)
        assertEquals(true, "TOTP_ENCRYPTION_KEY_ID" in hoconText)
        assertEquals(true, "TOTP_ENCRYPTION_KEY" in hoconText)
        assertEquals(true, "TOTP_ENCRYPTION_PREVIOUS_KEYS" in hoconText)

        assertEquals(true, "RETENTION_SYNC_EVENTS_DAYS" in hoconText)
        assertEquals(true, "RETENTION_PROXIMITY_NOTIFICATIONS_DAYS" in hoconText)
        assertEquals(true, "RETENTION_SECURITY_AUDIT_LOG_DAYS" in hoconText)
        assertEquals(true, "RETENTION_VEHICLE_LOCATIONS_HOURS" in hoconText)
        assertEquals(true, "RETENTION_VEHICLE_ACCESS_AUDIT_LOG_DAYS" in hoconText)
        assertEquals(true, "RETENTION_DEVICE_INSTALLATION_IDLE_DAYS" in hoconText)
        assertEquals(true, "LEGAL_PROVIDER_NAME" in hoconText)
        assertEquals(true, "LEGAL_DSA_USER_CONTACT_EMAIL" in hoconText)
    }

    @Test
    fun `staging and production reject blank TODO placeholder invalid email dot-invalid and non-https legal fields`() {
        val baseLegal = validProdLegal()
        val textMutators: List<(AppConfig.Legal, String) -> AppConfig.Legal> =
            listOf(
                { legal, v -> legal.copy(providerName = v) },
                { legal, v -> legal.copy(seatAddress = v) },
                { legal, v -> legal.copy(contactEmail = v) },
                { legal, v -> legal.copy(registrationCourt = v) },
                { legal, v -> legal.copy(registrationNumber = v) },
                { legal, v -> legal.copy(taxNumber = v) },
                { legal, v -> legal.copy(hostingProviderName = v) },
                { legal, v -> legal.copy(hostingProviderAddress = v) },
                { legal, v -> legal.copy(hostingProviderEmail = v) },
                { legal, v -> legal.copy(dsaAuthorityContactEmail = v) },
                { legal, v -> legal.copy(dsaUserContactEmail = v) },
                { legal, v -> legal.copy(dsaUserContactUrl = v) },
                { legal, v -> legal.copy(dsaAcceptedLanguages = v) },
            )
        val emailMutators: List<(AppConfig.Legal, String) -> AppConfig.Legal> =
            listOf(
                { legal, v -> legal.copy(contactEmail = v) },
                { legal, v -> legal.copy(hostingProviderEmail = v) },
                { legal, v -> legal.copy(dsaAuthorityContactEmail = v) },
                { legal, v -> legal.copy(dsaUserContactEmail = v) },
            )

        listOf("staging", "production").forEach { env ->
            assertLegalFieldsRejectedInEnvironment(
                env = env,
                baseLegal = baseLegal,
                textMutators = textMutators,
                emailMutators = emailMutators,
            )
        }
    }

    private fun assertLegalFieldsRejectedInEnvironment(
        env: String,
        baseLegal: AppConfig.Legal,
        textMutators: List<(AppConfig.Legal, String) -> AppConfig.Legal>,
        emailMutators: List<(AppConfig.Legal, String) -> AppConfig.Legal>,
    ) {
        validProdConfig(legal = baseLegal).validateForEnvironment(env)
        val badTextValues = listOf("", "   ", "TODO(legal/product): sample", "todo(pending)", "TODO: fill in")
        textMutators.forEach { mutate ->
            badTextValues.forEach { badValue ->
                assertFailsWith<IllegalArgumentException> {
                    validProdConfig(legal = mutate(baseLegal, badValue)).validateForEnvironment(env)
                }
            }
        }
        emailMutators.forEach { mutate ->
            listOf(
                "not-an-email",
                "contact@example.invalid",
                "contact@example.invalid.",
                "contact@INVALID",
            ).forEach { badEmail ->
                assertFailsWith<IllegalArgumentException> {
                    validProdConfig(legal = mutate(baseLegal, badEmail)).validateForEnvironment(env)
                }
            }
        }

        listOf(
            "http://example.com/dsa-contact",
            "https://example.invalid/dsa-contact",
            "https://example.invalid./dsa-contact",
            "https://sub.EXAMPLE.INVALID/dsa-contact",
            "https://example.com/dsa-contact?ref=1",
            "https://user@example.com/dsa-contact",
            "https://example.com/dsa-contact#top",
            "not-a-url",
        ).forEach { badUrl ->
            assertFailsWith<IllegalArgumentException> {
                validProdConfig(legal = baseLegal.copy(dsaUserContactUrl = badUrl))
                    .validateForEnvironment(env)
            }
        }

        assertFailsWith<IllegalArgumentException> {
            validProdConfig(legal = baseLegal.copy(dsaAcceptedLanguages = " , , "))
                .validateForEnvironment(env)
        }
    }

    @Test
    fun `local and test environments allow default TODO legal placeholders`() {
        listOf("local", "test").forEach { env ->
            validProdConfig(legal = AppConfig.Legal()).validateForEnvironment(env)
        }
    }
}
