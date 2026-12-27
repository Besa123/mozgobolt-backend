/*
 * SPDX-License-Identifier: Apache-2.0
 */

// These fields deserialize trusted deployment configuration; this is not an API response model.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.core.modules

import com.mozgobolt.core.data.security.Ed25519KeyCodec
import com.mozgobolt.core.data.validator.StandardEmailValidator
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.Locale

private const val MIN_PRODUCTION_SECRET_BYTES = 32
private const val MAX_TOKEN_HMAC_PREVIOUS_KEYS = 5
private const val ACTIVE_HMAC_ENV_NAME = "TOKEN_HMAC_KEY"
private const val DEFAULT_FROM_ADDRESS = "noreply@example.com"

@Suppress("HardcodedCredentials") // This is a known placeholder checked to prevent accidental production use.
private const val EXAMPLE_SECRET_PLACEHOLDER = "change-me-to-a-long-random-string"

@Serializable
data class AppConfig(
    val baseUrl: String = "http://localhost:8080",
    val database: Database,
    val jwt: Jwt,
    val security: Security,
    val cors: Cors,
    val email: Email,
    val media: Media = Media(),
    val clamAv: ClamAv = ClamAv(),
    val objectStorage: ObjectStorage = ObjectStorage(),
    val sentry: Sentry = Sentry(),
    val push: Push = Push(),
    val pubNub: PubNub = PubNub(),
    val redis: Redis = Redis(),
    val runtimeCapacity: RuntimeCapacityConfig = RuntimeCapacityConfig(),
    val metrics: Metrics = Metrics(),
    val retention: Retention = Retention(),
    val legal: Legal = Legal(),
) {
    @Serializable
    data class Database(
        val url: String,
        val user: String,
        val password: String,
        val directUrl: String = "",
        val migrationUser: String = "",
        val migrationPassword: String = "",
        val statementTimeoutMs: Int = 15_000,
        val lockTimeoutMs: Int = 3_000,
        val idleInTransactionTimeoutMs: Int = 30_000,
        val transactionTimeoutMs: Int = 60_000,
    )

    @Serializable
    data class Jwt(
        val keyId: String = "v1",
        val privateKey: String = "",
        val publicKey: String = "",
        val verificationPublicKeys: String = "",
        val secret: String = "",
        val issuer: String,
        val audience: String,
        val accessTokenExpiration: Long = 15,
        val refreshTokenExpiration: Long = 10_080,
    )

    @Serializable
    data class Security(
        val passwordPepper: String,
        val shouldCheckPasswordBreach: Boolean = true,
        val isDpopRequired: Boolean = false,
        val emailOutboxKeyId: String = "v1",
        val emailOutboxKey: String = "",
        val emailOutboxPreviousKeys: String = "",
        val totpEncryptionKeyId: String = "v1",
        val totpEncryptionKey: String = "",
        val totpEncryptionPreviousKeys: String = "",
        val tokenHmacKey: String = "",
        val tokenHmacPreviousKeys: String = "",
        val auditIpHmacKey: String = "",
        val rateLimitHmacKey: String = "",
        val idempotencyHmacKey: String = "",
        val paginationCursorKey: String = "",
        val liveVehicleAliasKey: String = "",
        val trustedProxies: String = "",
    )

    @Serializable
    data class Cors(
        val allowedHosts: String = "",
    )

    @Serializable
    data class Email(
        val resendApiKey: String = "",
        val fromAddress: String = "noreply@example.com",
        val verificationTokenExpirationHours: Long = 24,
        val resetTokenExpirationMinutes: Long = 15,
    )

    @Serializable
    data class Media(
        val localStorageDirectory: String = "./data/vehicle-images",
        val maxImageDimensionPixels: Int = 2048,
        val maxImagePixelCount: Long = 16_000_000L,
        val jpegQuality: Float = 0.85f,
        val allowedPictureHosts: String = "",
    )

    @Serializable
    data class ClamAv(
        val enabled: Boolean = false,
        val host: String = "localhost",
        val port: Int = 3310,
        val timeoutMs: Long = 5000,
    )

    @Serializable
    data class ObjectStorage(
        val enabled: Boolean = false,
        val endpoint: String = "",
        val bucket: String = "",
        val accessKeyId: String = "",
        val secretAccessKey: String = "",
        val region: String = "auto",
        val apiCallTimeoutMs: Long = 30_000,
        val apiCallAttemptTimeoutMs: Long = 10_000,
    )

    @Serializable
    data class Sentry(
        val dsn: String = "",
    )

    @Serializable
    data class Metrics(
        val enabled: Boolean = false,
        val authToken: String = "",
    )

    /** [serviceAccountJson] is the raw JSON content of a Firebase service-account key, never a
     * file path — read directly from an env var, same as every other secret in this class, never
     * hardcoded or checked into version control. No separate project-id field: the firebase-admin
     * SDK derives it from the service account's own embedded `project_id`. */
    @Serializable
    data class Push(
        val enabled: Boolean = false,
        val serviceAccountJson: String = "",
    )

    @Serializable
    data class PubNub(
        val enabled: Boolean = false,
        val publishKey: String = "",
        val subscribeKey: String = "",
        /** Server-only secret used for PubNub Access Manager and opaque user-channel derivation. */
        val secretKey: String = "",
    )

    /** Blank [url] (the default) means single-instance mode: every real-time hub falls back to a
     * [com.mozgobolt.core.data.messaging.NoOpMessageRelay], and this app works exactly as it does
     * without Redis at all. Set it only once you actually run more than one instance behind a
     * load balancer and need their in-memory hubs to stay in sync. */
    @Serializable
    data class Redis(
        val url: String = "",
    )

    @Serializable
    data class Retention(
        val syncEventsRetentionDays: Int = 30,
        val proximityNotificationsRetentionDays: Int = 30,
        val securityAuditLogRetentionDays: Int = 365,
        val vehicleLocationsRetentionHours: Int = 72,
        val vehicleAccessAuditLogRetentionDays: Int = 180,
        val deviceInstallationIdleDays: Int = 90,
    )

    @Serializable
    data class Legal(
        val providerName: String = "TODO(legal/product): company name",
        val seatAddress: String = "TODO(legal/product): registered seat address",
        val contactEmail: String = "TODO(legal/product): contact@example.invalid",
        val registrationCourt: String = "TODO(legal/product): registration court",
        val registrationNumber: String = "TODO(legal/product): registration number",
        val taxNumber: String = "TODO(legal/product): tax number",
        val hostingProviderName: String = "TODO(legal/product): hosting provider name",
        val hostingProviderAddress: String = "TODO(legal/product): hosting provider address",
        val hostingProviderEmail: String = "TODO(legal/product): hosting@example.invalid",
        val dsaAuthorityContactEmail: String = "TODO(legal/product): dsa-authority@example.invalid",
        val dsaUserContactEmail: String = "TODO(legal/product): dsa-user@example.invalid",
        val dsaUserContactUrl: String = "TODO(legal/product): https://example.invalid/contact",
        val dsaAcceptedLanguages: String = "hu,en",
    )
}

fun AppConfig.validateForEnvironment(environment: String) {
    val appEnv = AppEnvironment.from(environment)
    require(appEnv != AppEnvironment.UNKNOWN) {
        "Unknown ENVIRONMENT '$environment'; expected local, test, staging, or production"
    }
    require(runtimeCapacity.databasePoolSize > 0) {
        "DB_POOL_SIZE must be greater than zero"
    }
    require(runtimeCapacity.passwordHashConcurrency > 0) {
        "PASSWORD_HASH_CONCURRENCY must be greater than zero"
    }
    require(runtimeCapacity.imageProcessingConcurrency > 0) {
        "IMAGE_PROCESSING_CONCURRENCY must be greater than zero"
    }
    require(clamAv.timeoutMs in 1L..Int.MAX_VALUE.toLong()) {
        "CLAMAV_TIMEOUT_MS must be between 1 and ${Int.MAX_VALUE} milliseconds"
    }
    objectStorage.validateTimeouts()
    retention.validate()
    database.validateTimeoutsAndMigrationCredentials()

    if (pubNub.enabled) {
        require(pubNub.publishKey.isNotBlank()) { "PUBNUB_PUBLISH_KEY must be set when PubNub sync is enabled" }
        require(pubNub.subscribeKey.isNotBlank()) { "PUBNUB_SUBSCRIBE_KEY must be set when PubNub sync is enabled" }
        require(pubNub.secretKey.isNotBlank()) { "PUBNUB_SECRET_KEY must be set when PubNub sync is enabled" }
    }

    if (appEnv.isLocalOrTest) return
    validateProductionHardening()
}

private fun AppConfig.validateProductionHardening() {
    database.validateProductionSsl()
    database.validateProductionMigrationRole()
    jwt.validateProductionKeys()
    ProductionConfigValidator.validateSecurity(
        security = security,
        jwt = jwt,
        metrics = metrics,
        hasRedis = redis.url.isNotBlank(),
    )
    require(clamAv.enabled) {
        "CLAMAV_ENABLED must be true in production for vehicle-picture uploads"
    }
    ProductionConfigValidator.validateRedis(redis)
    require(isStrictHttpsUrl(baseUrl)) {
        "APP_BASE_URL must be an absolute HTTPS URL without credentials, query, or fragment in production"
    }
    val baseHost = requireNotNull(URI.create(baseUrl).host).lowercase(Locale.ROOT)
    ProductionConfigValidator.validateObjectStorage(objectStorage)
    sentry.validateProduction()
    ProductionConfigValidator.validateEmail(email = email, baseHost = baseHost)
    val corsHosts = cors.hosts()
    require(cors.allowedHosts.isNotBlank() && corsHosts.isNotEmpty()) {
        "CORS_ALLOWED_HOSTS must not be blank in production"
    }
    require(corsHosts.all { host -> '*' !in host && "://" !in host }) {
        "CORS_ALLOWED_HOSTS entries must be hostnames without '*' wildcards or '://' schemes in production"
    }
    legal.validateProduction()
}

private object ProductionConfigValidator {
    private val emailValidator = StandardEmailValidator()

    fun validateSecurity(
        security: AppConfig.Security,
        jwt: AppConfig.Jwt,
        metrics: AppConfig.Metrics,
        hasRedis: Boolean,
    ) {
        requireProductionSecret("PASSWORD_PEPPER", security.passwordPepper)
        validateVersionedEncryptionKeys(
            envPrefix = "EMAIL_OUTBOX",
            activeKeyId = security.emailOutboxKeyId,
            activeKey = security.emailOutboxKey,
            previousKeysRaw = security.emailOutboxPreviousKeys,
            previousKeys = security.parsedEmailOutboxPreviousKeys(),
        )
        validateVersionedEncryptionKeys(
            envPrefix = "TOTP_ENCRYPTION",
            activeKeyId = security.totpEncryptionKeyId,
            activeKey = security.totpEncryptionKey,
            previousKeysRaw = security.totpEncryptionPreviousKeys,
            previousKeys = security.parsedTotpPreviousKeys(),
        )
        requireProductionSecret("AUDIT_IP_HMAC_KEY", security.auditIpHmacKey)
        requireProductionSecret("IDEMPOTENCY_HMAC_KEY", security.idempotencyHmacKey)
        requireProductionSecret("PAGINATION_CURSOR_KEY", security.paginationCursorKey)
        requireProductionSecret("LIVE_VEHICLE_ALIAS_KEY", security.liveVehicleAliasKey)
        if (hasRedis) {
            requireProductionSecret("RATE_LIMIT_HMAC_KEY", security.rateLimitHmacKey)
        }
        if (metrics.enabled) {
            requireProductionSecret("METRICS_AUTH_TOKEN", metrics.authToken)
            require(metrics.authToken.none(Char::isWhitespace)) {
                "METRICS_AUTH_TOKEN must not contain whitespace in production"
            }
        }

        val distinctSecrets = collectDistinctSecrets(security, jwt, metrics, hasRedis)
        validateTokenHmacKeys(security, distinctSecrets)
        val uniqueValues = distinctSecrets.map { it.second }.toSet()
        val secretNames = distinctSecrets.joinToString { it.first }
        require(uniqueValues.size == distinctSecrets.size) {
            "Production cryptographic secrets ($secretNames) must all be distinct"
        }
        require(security.shouldCheckPasswordBreach) {
            "PASSWORD_BREACH_CHECK_ENABLED must be true in production"
        }
        val configuredProxies =
            security.trustedProxies
                .split(',')
                .map(String::trim)
                .filter(String::isNotBlank)
        require(configuredProxies.isNotEmpty()) {
            "TRUSTED_PROXIES must be configured in production so reverse-proxy client IPs do not collapse rate limits"
        }
    }

    fun validateTokenHmacKeys(
        security: AppConfig.Security,
        distinctSecrets: List<Pair<String, String>>,
    ) {
        requireProductionSecret(ACTIVE_HMAC_ENV_NAME, security.tokenHmacKey)
        if (security.tokenHmacPreviousKeys.isBlank()) return

        val previousKeys = security.parsedTokenHmacPreviousKeys()
        require(previousKeys.size <= MAX_TOKEN_HMAC_PREVIOUS_KEYS) {
            "TOKEN_HMAC_PREVIOUS_KEYS must contain at most $MAX_TOKEN_HMAC_PREVIOUS_KEYS entries in production"
        }
        val otherSecretValues =
            distinctSecrets
                .filterNot { (name, _) -> name == "TOKEN_HMAC_KEY" }
                .map { (_, value) -> value }
                .toSet()
        previousKeys.forEachIndexed { index, previousKey ->
            requireProductionSecret("TOKEN_HMAC_PREVIOUS_KEYS[$index]", previousKey)
            require(previousKey !in otherSecretValues) {
                "TOKEN_HMAC_PREVIOUS_KEYS[$index] must not reuse another production secret"
            }
        }
    }

    fun validateRedis(redis: AppConfig.Redis) {
        if (redis.url.isBlank()) return
        val uri = parseUriOrNull(redis.url)
        val isRedissHost =
            uri != null &&
                uri.scheme.equals("rediss", ignoreCase = true) &&
                !uri.host.isNullOrBlank()
        require(isRedissHost) {
            "REDIS_URL must be a valid rediss:// URI with a non-blank host in production"
        }
        val hasDisabledPeerVerify =
            requireNotNull(uri)
                .rawQuery
                .orEmpty()
                .split('&')
                .any { param ->
                    val name = param.substringBefore('=')
                    val value = param.substringAfter('=', missingDelimiterValue = "")
                    val isDisabledValue =
                        value.equals("false", ignoreCase = true) ||
                            value.equals("none", ignoreCase = true)
                    name.equals("verifyPeer", ignoreCase = true) && isDisabledValue
                }
        require(!hasDisabledPeerVerify) {
            "REDIS_URL must not disable TLS peer verification (verifyPeer) in production"
        }
    }

    fun validateObjectStorage(objectStorage: AppConfig.ObjectStorage) {
        require(objectStorage.enabled) {
            "OBJECT_STORAGE_ENABLED must be true in production"
        }
        require(isStrictHttpsUrl(objectStorage.endpoint)) {
            "OBJECT_STORAGE_ENDPOINT must be an absolute HTTPS URL without credentials, query, or fragment " +
                "in production"
        }
        require(objectStorage.bucket.isNotBlank()) {
            "OBJECT_STORAGE_BUCKET must be configured when object storage is enabled in production"
        }
        require(objectStorage.accessKeyId.isNotBlank()) {
            "OBJECT_STORAGE_ACCESS_KEY_ID must be configured when object storage is enabled in production"
        }
        require(objectStorage.secretAccessKey.isNotBlank()) {
            "OBJECT_STORAGE_SECRET_ACCESS_KEY must be configured when object storage is enabled in production"
        }
        val normalizedRegion = objectStorage.region.trim().lowercase(Locale.ROOT)
        val isEeaRegion =
            normalizedRegion.isNotEmpty() &&
                (normalizedRegion.startsWith("eu-") || normalizedRegion == "weur" || normalizedRegion == "eeur")
        require(isEeaRegion) {
            "OBJECT_STORAGE_REGION must be an EU/EEA region (eu-*, weur, or eeur) in production"
        }
    }

    fun validateEmail(
        email: AppConfig.Email,
        baseHost: String,
    ) {
        val trimmed = email.fromAddress.trim()
        require(trimmed.isNotEmpty()) { "EMAIL_FROM_ADDRESS must not be blank in production" }
        val normalized = emailValidator.normalize(trimmed)
        require(normalized != DEFAULT_FROM_ADDRESS) {
            buildString {
                append("EMAIL_FROM_ADDRESS must not use placeholder '")
                append(DEFAULT_FROM_ADDRESS)
                append("' in production")
            }
        }
        require(emailValidator.isValid(normalized)) {
            "EMAIL_FROM_ADDRESS must be a valid email address in production"
        }
        val emailDomain = normalized.substringAfter('@')
        val isFirstParty =
            emailDomain == baseHost ||
                emailDomain.endsWith(".$baseHost") ||
                baseHost.endsWith(".$emailDomain")
        require(isFirstParty) {
            buildString {
                append("EMAIL_FROM_ADDRESS domain '")
                append(emailDomain)
                append("' must match APP_BASE_URL host '")
                append(baseHost)
                append("' in production")
            }
        }
    }

    private fun collectDistinctSecrets(
        security: AppConfig.Security,
        jwt: AppConfig.Jwt,
        metrics: AppConfig.Metrics,
        hasRedis: Boolean,
    ): List<Pair<String, String>> =
        buildList {
            add("JWT_PRIVATE_KEY" to jwt.privateKey)
            add("PASSWORD_PEPPER" to security.passwordPepper)
            add("EMAIL_OUTBOX_KEY" to security.emailOutboxKey)
            add("TOTP_ENCRYPTION_KEY" to security.totpEncryptionKey)
            add(ACTIVE_HMAC_ENV_NAME to security.tokenHmacKey)
            add("AUDIT_IP_HMAC_KEY" to security.auditIpHmacKey)
            add("IDEMPOTENCY_HMAC_KEY" to security.idempotencyHmacKey)
            add("PAGINATION_CURSOR_KEY" to security.paginationCursorKey)
            add("LIVE_VEHICLE_ALIAS_KEY" to security.liveVehicleAliasKey)
            if (hasRedis) add("RATE_LIMIT_HMAC_KEY" to security.rateLimitHmacKey)
            if (metrics.enabled) add("METRICS_AUTH_TOKEN" to metrics.authToken)
        }

    private fun validateVersionedEncryptionKeys(
        envPrefix: String,
        activeKeyId: String,
        activeKey: String,
        previousKeysRaw: String,
        previousKeys: Map<String, String>,
    ) {
        requireProductionSecret("${envPrefix}_KEY", activeKey)
        require(
            activeKeyId.isNotBlank() &&
                activeKeyId.trim() == activeKeyId &&
                ':' !in activeKeyId,
        ) {
            "${envPrefix}_KEY_ID must not be blank, contain ':', or have leading/trailing whitespace in production"
        }
        if (previousKeysRaw.isNotBlank()) {
            previousKeys.forEach { (kid, secret) ->
                requireProductionSecret("${envPrefix}_PREVIOUS_KEYS[$kid]", secret)
            }
            val existingForActiveKid = previousKeys[activeKeyId]
            require(existingForActiveKid == null || existingForActiveKid == activeKey) {
                "${envPrefix}_PREVIOUS_KEYS entry for '$activeKeyId' conflicts with ${envPrefix}_KEY"
            }
        }
    }
}

private fun requireProductionSecret(
    envName: String,
    value: String,
) {
    require(value.isProductionSecret()) {
        "$envName must be a non-placeholder value of at least $MIN_PRODUCTION_SECRET_BYTES bytes in production"
    }
}

private fun AppConfig.Jwt.validateProductionKeys() {
    require(keyId.isNotBlank() && keyId.trim() == keyId) {
        "JWT_KEY_ID must not be blank or have leading/trailing whitespace in production"
    }
    require(privateKey.isNotBlank()) { "JWT_PRIVATE_KEY must be configured in production" }
    require(publicKey.isNotBlank()) { "JWT_PUBLIC_KEY must be configured in production" }
    val decodedPrivateKey = Ed25519KeyCodec.decodePrivateKey(privateKey)
    val decodedPublicKey = Ed25519KeyCodec.decodePublicKey(publicKey)
    require(Ed25519KeyCodec.verifyKeyPairMatch(decodedPrivateKey, decodedPublicKey)) {
        "JWT_PRIVATE_KEY and JWT_PUBLIC_KEY do not form a matching Ed25519 keypair"
    }
    if (verificationPublicKeys.isNotBlank()) {
        val parsedKeys = Ed25519KeyCodec.parseVerificationPublicKeys(verificationPublicKeys)
        val existingForActiveKid = parsedKeys[keyId]
        require(
            existingForActiveKid == null ||
                existingForActiveKid.encoded.contentEquals(decodedPublicKey.encoded),
        ) {
            "JWT_VERIFICATION_PUBLIC_KEYS entry for '$keyId' conflicts with JWT_PUBLIC_KEY"
        }
    }
}

private fun AppConfig.Database.validateTimeoutsAndMigrationCredentials() {
    require(statementTimeoutMs > 0) {
        "DB_STATEMENT_TIMEOUT_MS must be greater than zero"
    }
    require(lockTimeoutMs > 0) {
        "DB_LOCK_TIMEOUT_MS must be greater than zero"
    }
    require(idleInTransactionTimeoutMs > 0) {
        "DB_IDLE_IN_TRANSACTION_TIMEOUT_MS must be greater than zero"
    }
    require(transactionTimeoutMs > 0) {
        "DB_TRANSACTION_TIMEOUT_MS must be greater than zero"
    }
    require(migrationUser.isBlank() == migrationPassword.isBlank()) {
        "DB_MIGRATION_USER and DB_MIGRATION_PASSWORD must either both be set or both be blank"
    }
}

private fun AppConfig.Database.validateProductionSsl() {
    require(url.hasSslVerifyFullParam()) {
        "DB_URL must include query parameter sslmode=verify-full in production"
    }
    if (directUrl.isNotBlank()) {
        require(directUrl.hasSslVerifyFullParam()) {
            "DB_DIRECT_URL must include query parameter sslmode=verify-full when set in production"
        }
    }
}

private fun AppConfig.Database.validateProductionMigrationRole() {
    require(migrationUser.isNotBlank()) {
        "DB_MIGRATION_USER must be configured in production"
    }
    require(migrationPassword.isNotBlank()) {
        "DB_MIGRATION_PASSWORD must be configured in production"
    }
    require(migrationUser.trim().lowercase(Locale.ROOT) != user.trim().lowercase(Locale.ROOT)) {
        "DB_MIGRATION_USER must differ from DB_USER in production so runtime queries cannot bypass RLS"
    }
}

/** Validates migration-only database settings, enforcing SSL in production and paired credentials. */
internal fun AppConfig.Database.validateForMigration(environment: String) {
    val appEnv = AppEnvironment.from(environment)
    require(appEnv != AppEnvironment.UNKNOWN) {
        "Unknown ENVIRONMENT '$environment'; expected local, test, staging, or production"
    }
    val hasRuntimeUrl = url.isNotBlank()
    val hasDirectUrl = directUrl.isNotBlank()
    require(hasRuntimeUrl || hasDirectUrl) {
        "DB_DIRECT_URL or DB_URL must be configured for --migrate-only"
    }
    val hasRuntimeUser = user.isNotBlank()
    val hasMigrationUser = migrationUser.isNotBlank()
    require(hasRuntimeUser || hasMigrationUser) {
        "DB_MIGRATION_USER or DB_USER must be configured for --migrate-only"
    }
    require(migrationUser.isBlank() == migrationPassword.isBlank()) {
        "DB_MIGRATION_USER and DB_MIGRATION_PASSWORD must either both be set or both be blank"
    }
    if (appEnv.isProductionHardened) {
        val effectiveUrl = effectiveDirectUrl()
        require(effectiveUrl.hasSslVerifyFullParam()) {
            "Migration database URL must include query parameter sslmode=verify-full in production"
        }
    }
}

private fun String.hasSslVerifyFullParam(): Boolean {
    val query = substringAfter('?', missingDelimiterValue = "").substringBefore('#')
    if (query.isBlank()) return false
    val sslModes =
        query
            .split('&')
            .mapNotNull { param ->
                val separatorIndex = param.indexOf('=')
                if (separatorIndex <= 0) {
                    null
                } else {
                    val key = param.substring(0, separatorIndex)
                    val value = param.substring(separatorIndex + 1)
                    value.takeIf { key.equals("sslmode", ignoreCase = true) }
                }
            }
    return sslModes.isNotEmpty() && sslModes.all { it.equals("verify-full", ignoreCase = true) }
}

private fun String.isProductionSecret(): Boolean =
    isNotBlank() &&
        this != EXAMPLE_SECRET_PLACEHOLDER &&
        trim().encodeToByteArray().size >= MIN_PRODUCTION_SECRET_BYTES
