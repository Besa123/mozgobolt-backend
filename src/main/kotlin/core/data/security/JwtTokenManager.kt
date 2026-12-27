/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.exceptions.JWTVerificationException
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.GeneratedRefreshToken
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import io.github.oshai.kotlinlogging.KotlinLogging
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

class JwtTokenManager(
    private val activeKeyId: String,
    signingPrivateKey: PrivateKey,
    verificationKeys: Map<String, PublicKey>,
    private val audience: String,
    private val issuer: String,
    private val accessTokenExpiration: Duration = DEFAULT_ACCESS_TOKEN_EXPIRATION,
    private val refreshTokenExpiration: Duration = DEFAULT_REFRESH_TOKEN_EXPIRATION,
    private val clock: Clock = Clock.systemUTC(),
    private val clockSkewLeewaySeconds: Long = DEFAULT_CLOCK_SKEW_LEEWAY_SECONDS,
    tokenHashKey: String,
    previousTokenHashKeys: List<String> = emptyList(),
) : TokenManager {
    private val accessAlgorithm =
        Ed25519JwtAlgorithm(
            signingPrivateKey = signingPrivateKey,
            verificationKeys = verificationKeys,
            expectedJoseType = ACCESS_TOKEN_JOSE_TYP,
        )

    private val refreshAlgorithm =
        Ed25519JwtAlgorithm(
            signingPrivateKey = signingPrivateKey,
            verificationKeys = verificationKeys,
            expectedJoseType = REFRESH_TOKEN_JOSE_TYP,
        )

    private val tokenHashKeySpec: SecretKeySpec
    private val previousTokenHashKeySpecs: List<SecretKeySpec>

    private val refreshTokenVerifier: JWTVerifier by lazy {
        verifierFor(AuthConstants.TOKEN_TYPE_REFRESH, refreshAlgorithm)
    }

    val accessTokenVerifier: JWTVerifier by lazy {
        verifierFor(AuthConstants.TOKEN_TYPE_ACCESS, accessAlgorithm)
    }

    init {
        require(activeKeyId.isNotBlank() && activeKeyId.trim() == activeKeyId) {
            "activeKeyId must not be blank or have leading/trailing whitespace"
        }
        require(clockSkewLeewaySeconds >= 0) { "clockSkewLeewaySeconds must be non-negative" }
        require(tokenHashKey.isNotBlank()) { "tokenHashKey must not be blank" }
        require(previousTokenHashKeys.all(String::isNotBlank)) {
            "previousTokenHashKeys entries must not be blank"
        }
        tokenHashKeySpec = SecretKeySpec(tokenHashKey.toByteArray(Charsets.UTF_8), HMAC_SHA256_ALGORITHM)
        previousTokenHashKeySpecs =
            previousTokenHashKeys
                .asSequence()
                .filter { it != tokenHashKey }
                .distinct()
                .map { SecretKeySpec(it.toByteArray(Charsets.UTF_8), HMAC_SHA256_ALGORITHM) }
                .toList()
        val activePublicKey =
            requireNotNull(verificationKeys[activeKeyId]) {
                "verificationKeys must contain activeKeyId '$activeKeyId'"
            }
        require(Ed25519KeyCodec.verifyKeyPairMatch(signingPrivateKey, activePublicKey)) {
            "signingPrivateKey does not match verificationKeys['$activeKeyId']"
        }
    }

    constructor(
        secret: String,
        audience: String,
        issuer: String,
        accessTokenExpiration: Duration = DEFAULT_ACCESS_TOKEN_EXPIRATION,
        refreshTokenExpiration: Duration = DEFAULT_REFRESH_TOKEN_EXPIRATION,
        clock: Clock = Clock.systemUTC(),
        tokenHashKey: String = secret,
        previousTokenHashKeys: List<String> = emptyList(),
    ) : this(
        activeKeyId = LOCAL_KEY_ID,
        signingPrivateKey = localKeyPairFor(secret).private,
        verificationKeys = mapOf(LOCAL_KEY_ID to localKeyPairFor(secret).public),
        audience = audience,
        issuer = issuer,
        accessTokenExpiration = accessTokenExpiration,
        refreshTokenExpiration = refreshTokenExpiration,
        clock = clock,
        tokenHashKey = tokenHashKey,
        previousTokenHashKeys = previousTokenHashKeys,
    )

    private fun verifierFor(
        tokenType: String,
        algorithm: Ed25519JwtAlgorithm,
    ): JWTVerifier {
        val verification =
            JWT
                .require(algorithm)
                .withAudience(audience)
                .withIssuer(issuer)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, tokenType)
                .withClaimPresence(CLAIM_EXPIRES_AT)
                .acceptLeeway(clockSkewLeewaySeconds)

        // Auth0 4.6 exposes build(Clock) on its concrete verification class, not the interface.
        val clockAwareVerification = verification as? JWTVerifier.BaseVerification ?: error(NO_CLOCK_SUPPORT_MESSAGE)
        return clockAwareVerification.build(clock)
    }

    override fun generateAccessToken(
        userId: Long,
        role: String,
        familyId: String,
        issuedAt: Instant,
    ): String =
        generateAccessToken(
            userId = userId,
            role = role,
            familyId = familyId,
            issuedAt = issuedAt,
            dpopJkt = null,
        )

    override fun generateAccessToken(
        userId: Long,
        role: String,
        familyId: String,
        issuedAt: Instant,
        dpopJkt: String?,
    ): String {
        require(userId > 0L) { "userId must be positive" }
        require(role.isNotBlank()) { "role must not be blank" }
        require(dpopJkt == null || dpopJkt.isNotBlank()) { "dpopJkt must not be blank when provided" }
        val issuedAtTruncated = issuedAt.truncatedTo(ChronoUnit.SECONDS)
        val expirationDate =
            issuedAt
                .plus(accessTokenExpiration.toJavaDuration())
                .truncatedTo(ChronoUnit.SECONDS)

        val builder =
            JWT
                .create()
                .withHeader(mapOf("typ" to ACCESS_TOKEN_JOSE_TYP))
                .withKeyId(activeKeyId)
                .withAudience(audience)
                .withIssuer(issuer)
                .withJWTId(UUID.randomUUID().toString())
                .withIssuedAt(issuedAtTruncated)
                .withNotBefore(issuedAtTruncated)
                .withExpiresAt(expirationDate)
                .withClaim(AuthConstants.CLAIM_USER_ID, userId)
                .withClaim(AuthConstants.CLAIM_USER_ROLE, role)
                .withClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID, familyId)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_ACCESS)
        if (dpopJkt != null) {
            builder.withClaim(AuthConstants.CLAIM_CNF, mapOf(AuthConstants.CLAIM_JKT to dpopJkt))
        }
        return builder.sign(accessAlgorithm)
    }

    override fun generateRefreshToken(
        userId: Long,
        issuedAt: Instant,
        familyExpiresAt: Instant?,
    ): GeneratedRefreshToken {
        require(userId > 0L) { "userId must be positive" }
        val issuedAtTruncated = issuedAt.truncatedTo(ChronoUnit.SECONDS)
        val rollingExpiration =
            issuedAt
                .plus(refreshTokenExpiration.toJavaDuration())
                .truncatedTo(ChronoUnit.SECONDS)
        val expirationDate =
            familyExpiresAt
                ?.truncatedTo(ChronoUnit.SECONDS)
                ?.let { minOf(rollingExpiration, it) }
                ?: rollingExpiration

        val token =
            JWT
                .create()
                .withHeader(mapOf("typ" to REFRESH_TOKEN_JOSE_TYP))
                .withKeyId(activeKeyId)
                .withAudience(audience)
                .withIssuer(issuer)
                .withJWTId(UUID.randomUUID().toString())
                .withIssuedAt(issuedAtTruncated)
                .withNotBefore(issuedAtTruncated)
                .withExpiresAt(expirationDate)
                .withClaim(AuthConstants.CLAIM_USER_ID, userId)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_REFRESH)
                .sign(refreshAlgorithm)

        return GeneratedRefreshToken(token = token, expiresAt = expirationDate)
    }

    override fun verifyAndGetUserIdFromRefreshToken(token: String) =
        try {
            val decodedJWT = refreshTokenVerifier.verify(token)
            if (decodedJWT.type == REFRESH_TOKEN_JOSE_TYP) {
                decodedJWT.getClaim(AuthConstants.CLAIM_USER_ID).asLong()
            } else {
                null
            }
        } catch (_: JWTVerificationException) {
            null
        }

    override fun hashTokenForStorage(token: String): String = hashTokenWithKeySpec(token, tokenHashKeySpec)

    override fun candidateTokenHashesForLookup(rawToken: String): List<String> =
        buildList(1 + previousTokenHashKeySpecs.size) {
            add(hashTokenWithKeySpec(rawToken, tokenHashKeySpec))
            previousTokenHashKeySpecs.forEach { keySpec ->
                add(hashTokenWithKeySpec(rawToken, keySpec))
            }
        }.distinct()

    private fun hashTokenWithKeySpec(
        token: String,
        keySpec: SecretKeySpec,
    ): String {
        val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
        mac.init(keySpec)
        val message = "$DB_TOKEN_HASH_DOMAIN$token".toByteArray(Charsets.UTF_8)
        return mac.doFinal(message).toHexString()
    }

    companion object {
        private const val NO_CLOCK_SUPPORT_MESSAGE = "Auth0 verification builder does not support a custom clock"

        /** Public JOSE `typ` header value for access tokens — not a credential. */
        @Suppress("HardcodedCredentials")
        const val ACCESS_TOKEN_JOSE_TYP = "application/at+jwt"

        /** Public JOSE `typ` header value for refresh tokens — not a credential. */
        @Suppress("HardcodedCredentials")
        const val REFRESH_TOKEN_JOSE_TYP = "rt+jwt"
        const val DEFAULT_CLOCK_SKEW_LEEWAY_SECONDS = 30L
        private const val LOCAL_KEY_ID = "local-v1"
        private const val CLAIM_EXPIRES_AT = "exp"
        private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"

        // Domain-separation prefix for token hashing — public input, not a credential.
        @Suppress("HardcodedCredentials")
        private const val DB_TOKEN_HASH_DOMAIN = "mozgo-db-token-hash-v1:"
        private val DEFAULT_ACCESS_TOKEN_EXPIRATION = 15.minutes
        private val DEFAULT_REFRESH_TOKEN_EXPIRATION = 7.days
        private val localKeyPairs = ConcurrentHashMap<String, KeyPair>()

        fun fromConfig(
            jwt: AppConfig.Jwt,
            tokenHashKey: String,
            previousTokenHashKeys: List<String> = emptyList(),
            clock: Clock = Clock.systemUTC(),
            runtimeEnvironment: String,
        ): JwtTokenManager {
            require(tokenHashKey.isNotBlank()) { "TOKEN_HMAC_KEY must not be blank" }
            if (jwt.privateKey.isBlank()) {
                check(!AppEnvironment.from(runtimeEnvironment).isProductionHardened) {
                    "JWT_PRIVATE_KEY and JWT_PUBLIC_KEY must be configured in production"
                }
                require(jwt.secret.isNotBlank()) {
                    "Either JWT_PRIVATE_KEY or JWT_SECRET must be configured"
                }
                logger.warn {
                    "JWT_PRIVATE_KEY is blank; falling back to process-ephemeral single-JVM Ed25519 keys. " +
                        "Tokens will not survive restarts or verify across multiple processes or nodes; " +
                        "configure JWT_PRIVATE_KEY and JWT_PUBLIC_KEY for cross-process verification."
                }
                return JwtTokenManager(
                    secret = jwt.secret,
                    audience = jwt.audience,
                    issuer = jwt.issuer,
                    accessTokenExpiration = jwt.accessTokenExpiration.minutes,
                    refreshTokenExpiration = jwt.refreshTokenExpiration.minutes,
                    clock = clock,
                    tokenHashKey = tokenHashKey,
                    previousTokenHashKeys = previousTokenHashKeys,
                )
            }
            require(jwt.keyId.isNotBlank() && jwt.keyId.trim() == jwt.keyId) {
                "JWT_KEY_ID must not be blank or have leading/trailing whitespace when JWT_PRIVATE_KEY is configured"
            }
            require(jwt.publicKey.isNotBlank()) {
                "JWT_PUBLIC_KEY must be configured when JWT_PRIVATE_KEY is configured"
            }
            val privateKey = Ed25519KeyCodec.decodePrivateKey(jwt.privateKey)
            val activePublicKey = Ed25519KeyCodec.decodePublicKey(jwt.publicKey)
            val verificationKeys =
                mergeVerificationKeys(
                    activeKeyId = jwt.keyId,
                    activePublicKey = activePublicKey,
                    additionalRaw = jwt.verificationPublicKeys,
                )
            return JwtTokenManager(
                activeKeyId = jwt.keyId,
                signingPrivateKey = privateKey,
                verificationKeys = verificationKeys,
                audience = jwt.audience,
                issuer = jwt.issuer,
                accessTokenExpiration = jwt.accessTokenExpiration.minutes,
                refreshTokenExpiration = jwt.refreshTokenExpiration.minutes,
                clock = clock,
                tokenHashKey = tokenHashKey,
                previousTokenHashKeys = previousTokenHashKeys,
            )
        }

        private fun mergeVerificationKeys(
            activeKeyId: String,
            activePublicKey: PublicKey,
            additionalRaw: String,
        ): Map<String, PublicKey> {
            val parsedAdditional = Ed25519KeyCodec.parseVerificationPublicKeys(additionalRaw)
            val existingForActiveKid = parsedAdditional[activeKeyId]
            require(
                existingForActiveKid == null ||
                    existingForActiveKid.encoded.contentEquals(activePublicKey.encoded),
            ) {
                "JWT_VERIFICATION_PUBLIC_KEYS entry for '$activeKeyId' conflicts with JWT_PUBLIC_KEY"
            }
            return parsedAdditional + (activeKeyId to activePublicKey)
        }

        private fun localKeyPairFor(secret: String): KeyPair {
            require(secret.isNotBlank()) { "JWT secret must not be blank" }
            return localKeyPairs.computeIfAbsent(sha256Hex(secret)) { Ed25519KeyCodec.generateKeyPair() }
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(input.toByteArray(Charsets.UTF_8)).toHexString()
        }
    }
}
