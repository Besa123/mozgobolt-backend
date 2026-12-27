/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.modules.AppConfig
import java.security.KeyPair
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JwtTokenManagerTest {
    private fun newKeyPair(): KeyPair = Ed25519KeyCodec.generateKeyPair()

    private fun newManager(
        keyId: String = "v1",
        keyPair: KeyPair = newKeyPair(),
        verificationKeys: Map<String, java.security.PublicKey> = mapOf(keyId to keyPair.public),
        clock: Clock = Clock.systemUTC(),
        tokenHashKey: String = UUID.randomUUID().toString(),
    ): JwtTokenManager =
        JwtTokenManager(
            activeKeyId = keyId,
            signingPrivateKey = keyPair.private,
            verificationKeys = verificationKeys,
            audience = TEST_AUDIENCE,
            issuer = TEST_ISSUER,
            clock = clock,
            tokenHashKey = tokenHashKey,
        )

    @Test
    fun `an access token verifies with EdDSA, kid, and temporal claims`() {
        val issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val manager = newManager(clock = Clock.fixed(issuedAt, ZoneOffset.UTC))

        val token =
            manager.generateAccessToken(
                userId = 42,
                role = "VENDOR",
                familyId = "family-42",
                issuedAt = issuedAt,
            )

        val decoded = manager.accessTokenVerifier.verify(token)

        assertEquals("EdDSA", decoded.algorithm)
        assertEquals("v1", decoded.keyId)
        assertEquals(JwtTokenManager.ACCESS_TOKEN_JOSE_TYP, decoded.type)
        assertEquals(issuedAt, decoded.issuedAt.toInstant())
        assertEquals(issuedAt, decoded.notBefore.toInstant())
        assertEquals(issuedAt.plus(15, ChronoUnit.MINUTES), decoded.expiresAt.toInstant())
        assertEquals(42L, decoded.getClaim(AuthConstants.CLAIM_USER_ID).asLong())
        assertEquals("VENDOR", decoded.getClaim(AuthConstants.CLAIM_USER_ROLE).asString())
        assertEquals("family-42", decoded.getClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID).asString())
        assertEquals(AuthConstants.TOKEN_TYPE_ACCESS, decoded.getClaim(AuthConstants.CLAIM_TOKEN_TYPE).asString())
        assertTrue(decoded.getClaim(AuthConstants.CLAIM_CNF).isMissing)
    }

    @Test
    fun `access token embeds cnf jkt when dpopJkt is supplied and omits cnf when null`() {
        val issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val manager = newManager(clock = Clock.fixed(issuedAt, ZoneOffset.UTC))
        val expectedJkt = "jkt-${UUID.randomUUID()}"

        val boundToken =
            manager.generateAccessToken(
                userId = 42,
                role = "BUYER",
                familyId = "family-42",
                issuedAt = issuedAt,
                dpopJkt = expectedJkt,
            )
        val unboundToken =
            manager.generateAccessToken(
                userId = 42,
                role = "BUYER",
                familyId = "family-42",
                issuedAt = issuedAt,
                dpopJkt = null,
            )

        val decodedBound = manager.accessTokenVerifier.verify(boundToken)
        val cnfMap = decodedBound.getClaim(AuthConstants.CLAIM_CNF).asMap()
        assertEquals(mapOf(AuthConstants.CLAIM_JKT to expectedJkt), cnfMap)

        val decodedUnbound = manager.accessTokenVerifier.verify(unboundToken)
        assertTrue(decodedUnbound.getClaim(AuthConstants.CLAIM_CNF).isMissing)

        assertFailsWith<IllegalArgumentException> {
            manager.generateAccessToken(
                userId = 42,
                role = "BUYER",
                familyId = "family-42",
                issuedAt = issuedAt,
                dpopJkt = "   ",
            )
        }
    }

    @Test
    fun `access token expiry is derived only from its supplied issue time`() {
        val issuedAt = Instant.parse("2030-01-02T03:04:05.987654Z")
        val manager = newManager(clock = Clock.fixed(issuedAt, ZoneOffset.UTC))

        val token =
            manager.generateAccessToken(
                userId = 42,
                role = "BUYER",
                familyId = "family-42",
                issuedAt = issuedAt,
            )

        assertEquals(
            issuedAt.plus(15, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS),
            JWT.decode(token).expiresAt.toInstant(),
        )
    }

    @Test
    fun `a refresh token verifies and resolves back to the user id with kid and EdDSA`() {
        val now = Instant.now()
        val manager = newManager()
        val token = manager.generateRefreshToken(userId = 7, issuedAt = now).token
        val decoded = JWT.decode(token)

        assertEquals("EdDSA", decoded.algorithm)
        assertEquals("v1", decoded.keyId)
        assertEquals(JwtTokenManager.REFRESH_TOKEN_JOSE_TYP, decoded.type)
        assertEquals(now.truncatedTo(ChronoUnit.SECONDS), decoded.issuedAt.toInstant())
        assertEquals(now.truncatedTo(ChronoUnit.SECONDS), decoded.notBefore.toInstant())
        assertEquals(7L, manager.verifyAndGetUserIdFromRefreshToken(token))
    }

    @Test
    fun `a rotated refresh token cannot outlive its original family expiry`() {
        val issuedAt = Instant.now()
        val manager = newManager()
        val familyExpiresAt = issuedAt.plus(5, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)

        val generated =
            manager.generateRefreshToken(
                userId = 7,
                issuedAt = issuedAt,
                familyExpiresAt = familyExpiresAt,
            )

        assertEquals(familyExpiresAt, generated.expiresAt)
        assertEquals(generated.expiresAt, JWT.decode(generated.token).expiresAt.toInstant())
    }

    @Test
    fun `refresh token expiry defaults to 7 days from supplied issue time`() {
        val issuedAt = Instant.parse("2030-01-02T03:04:05.987654Z")
        val manager = newManager(clock = Clock.fixed(issuedAt, ZoneOffset.UTC))

        val generated = manager.generateRefreshToken(userId = 7, issuedAt = issuedAt)

        val expectedExpiry = issuedAt.plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        assertEquals(expectedExpiry, generated.expiresAt)
        assertEquals(expectedExpiry, JWT.decode(generated.token).expiresAt.toInstant())
        assertFalse(generated.toString().contains(generated.token))
    }

    @Test
    fun `an access token is not accepted where a refresh token is expected`() {
        val manager = newManager()
        val accessToken =
            manager.generateAccessToken(
                userId = 1,
                role = "BUYER",
                familyId = "family-1",
                issuedAt = Instant.now(),
            )

        assertNull(manager.verifyAndGetUserIdFromRefreshToken(accessToken))
    }

    @Test
    fun `a refresh token does not verify against the access token verifier`() {
        val manager = newManager()
        val refreshToken = manager.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token

        assertFailsToVerifyAsAccessToken(manager, refreshToken)
    }

    @Test
    fun `a malformed or tampered token is rejected`() {
        val manager = newManager()
        val token = manager.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token
        val index = token.length - 2
        val tampered = token.take(index) + (if (token[index] == 'A') 'B' else 'A') + token.substring(index + 1)

        assertNull(manager.verifyAndGetUserIdFromRefreshToken(tampered))
        assertFailsToVerifyAsAccessToken(manager, tampered)
    }

    @Test
    fun `a token signed with a different keypair or secret is rejected`() {
        val managerA = newManager()
        val managerB = newManager()
        val tokenFromB = managerB.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token
        val accessFromB =
            managerB.generateAccessToken(
                userId = 1,
                role = "BUYER",
                familyId = "fam-1",
                issuedAt = Instant.now(),
            )

        assertNull(managerA.verifyAndGetUserIdFromRefreshToken(tokenFromB))
        assertFailsToVerifyAsAccessToken(managerA, accessFromB)

        val secretManagerA = JwtTokenManager(UUID.randomUUID().toString(), TEST_AUDIENCE, TEST_ISSUER)
        val secretManagerB = JwtTokenManager(UUID.randomUUID().toString(), TEST_AUDIENCE, TEST_ISSUER)
        val refreshFromSecretB = secretManagerB.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token
        assertNull(secretManagerA.verifyAndGetUserIdFromRefreshToken(refreshFromSecretB))
    }

    @Test
    fun `multi-key kid rotation verifies prior kid while listed and rejects once removed`() {
        val kp1 = newKeyPair()
        val kp2 = newKeyPair()
        val now = Instant.now()

        val managerV1 = newManager(keyId = "v1", keyPair = kp1)
        val v1Access = managerV1.generateAccessToken(1L, "BUYER", "fam-1", now)
        val v1Refresh = managerV1.generateRefreshToken(1L, now).token

        val managerRotated =
            newManager(
                keyId = "v2",
                keyPair = kp2,
                verificationKeys = mapOf("v1" to kp1.public, "v2" to kp2.public),
            )
        val v2Access = managerRotated.generateAccessToken(2L, "VENDOR", "fam-2", now)
        val v2Refresh = managerRotated.generateRefreshToken(2L, now).token

        assertEquals("v1", JWT.decode(v1Access).keyId)
        assertEquals("v2", JWT.decode(v2Access).keyId)
        assertEquals(
            1L,
            managerRotated.accessTokenVerifier
                .verify(v1Access)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertEquals(1L, managerRotated.verifyAndGetUserIdFromRefreshToken(v1Refresh))
        assertEquals(
            2L,
            managerRotated.accessTokenVerifier
                .verify(v2Access)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertEquals(2L, managerRotated.verifyAndGetUserIdFromRefreshToken(v2Refresh))

        val managerV2Only = newManager(keyId = "v2", keyPair = kp2)
        assertFailsToVerifyAsAccessToken(managerV2Only, v1Access)
        assertNull(managerV2Only.verifyAndGetUserIdFromRefreshToken(v1Refresh))
        assertEquals(
            2L,
            managerV2Only.accessTokenVerifier
                .verify(v2Access)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertEquals(2L, managerV2Only.verifyAndGetUserIdFromRefreshToken(v2Refresh))
    }

    @Test
    fun `tokens with unknown, missing, or blank kid are rejected`() {
        val kp = newKeyPair()
        val manager = newManager(keyId = "v1", keyPair = kp)

        val unknownKidAccess = craftEd25519Token(kp, kid = "v99", type = AuthConstants.TOKEN_TYPE_ACCESS)
        val unknownKidRefresh = craftEd25519Token(kp, kid = "v99", type = AuthConstants.TOKEN_TYPE_REFRESH)
        val missingKidAccess = craftEd25519Token(kp, kid = null, type = AuthConstants.TOKEN_TYPE_ACCESS)
        val blankKidRefresh = craftEd25519Token(kp, kid = "   ", type = AuthConstants.TOKEN_TYPE_REFRESH)

        assertFailsToVerifyAsAccessToken(manager, unknownKidAccess)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(unknownKidRefresh))
        assertFailsToVerifyAsAccessToken(manager, missingKidAccess)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(blankKidRefresh))
    }

    @Test
    fun `alg none and HS256 downgrade attacks are rejected`() {
        val kp = newKeyPair()
        val manager = newManager(keyId = "v1", keyPair = kp)
        val futureExp = Instant.now().plus(5, ChronoUnit.MINUTES)

        val algNoneAccess =
            JWT
                .create()
                .withHeader(mapOf("typ" to JwtTokenManager.ACCESS_TOKEN_JOSE_TYP))
                .withKeyId("v1")
                .withAudience(TEST_AUDIENCE)
                .withIssuer(TEST_ISSUER)
                .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_ACCESS)
                .withExpiresAt(futureExp)
                .sign(Algorithm.none())

        val algNoneRefresh =
            JWT
                .create()
                .withHeader(mapOf("typ" to JwtTokenManager.REFRESH_TOKEN_JOSE_TYP))
                .withKeyId("v1")
                .withAudience(TEST_AUDIENCE)
                .withIssuer(TEST_ISSUER)
                .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_REFRESH)
                .withExpiresAt(futureExp)
                .sign(Algorithm.none())

        val hs256DowngradeAccess =
            JWT
                .create()
                .withHeader(mapOf("typ" to JwtTokenManager.ACCESS_TOKEN_JOSE_TYP))
                .withKeyId("v1")
                .withAudience(TEST_AUDIENCE)
                .withIssuer(TEST_ISSUER)
                .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_ACCESS)
                .withExpiresAt(futureExp)
                .sign(Algorithm.HMAC256(kp.public.encoded))

        val hs256DowngradeRefresh =
            JWT
                .create()
                .withHeader(mapOf("typ" to JwtTokenManager.REFRESH_TOKEN_JOSE_TYP))
                .withKeyId("v1")
                .withAudience(TEST_AUDIENCE)
                .withIssuer(TEST_ISSUER)
                .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_REFRESH)
                .withExpiresAt(futureExp)
                .sign(Algorithm.HMAC256(kp.public.encoded))

        assertFailsToVerifyAsAccessToken(manager, algNoneAccess)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(algNoneRefresh))
        assertFailsToVerifyAsAccessToken(manager, hs256DowngradeAccess)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(hs256DowngradeRefresh))
    }

    @Test
    fun `tokens containing forbidden JOSE headers are rejected even with valid signature`() {
        val kp = newKeyPair()
        val manager = newManager(keyId = "v1", keyPair = kp)

        val forbiddenHeaders =
            listOf(
                "jwk" to mapOf("kty" to "OKP"),
                "jku" to "https://attacker.invalid/jwks.json",
                "x5u" to "https://attacker.invalid/cert.pem",
                "x5c" to listOf("MIIBIjAN"),
                "crit" to listOf("exp"),
            )

        forbiddenHeaders.forEach { (headerName, headerValue) ->
            val accessToken =
                craftEd25519Token(
                    keyPair = kp,
                    kid = "v1",
                    type = AuthConstants.TOKEN_TYPE_ACCESS,
                    extraHeaders = mapOf(headerName to headerValue),
                )
            val refreshToken =
                craftEd25519Token(
                    keyPair = kp,
                    kid = "v1",
                    type = AuthConstants.TOKEN_TYPE_REFRESH,
                    extraHeaders = mapOf(headerName to headerValue),
                )

            assertFailsToVerifyAsAccessToken(manager, accessToken)
            assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshToken))
        }
    }

    @Test
    fun `access and refresh verifiers reject tokens with missing or mismatched JOSE typ header`() {
        val kp = newKeyPair()
        val manager = newManager(keyId = "v1", keyPair = kp)

        val accessMissingTyp =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                joseTypOverride = null,
                includeTypHeader = false,
            )
        val accessGenericJwtTyp =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                joseTypOverride = "JWT",
            )
        val accessWithRefreshTyp =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                joseTypOverride = JwtTokenManager.REFRESH_TOKEN_JOSE_TYP,
            )
        val refreshMissingTyp =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                joseTypOverride = null,
                includeTypHeader = false,
            )
        val refreshGenericJwtTyp =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                joseTypOverride = "JWT",
            )
        val refreshWithAccessTyp =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                joseTypOverride = JwtTokenManager.ACCESS_TOKEN_JOSE_TYP,
            )

        assertFailsToVerifyAsAccessToken(manager, accessMissingTyp)
        assertFailsToVerifyAsAccessToken(manager, accessGenericJwtTyp)
        assertFailsToVerifyAsAccessToken(manager, accessWithRefreshTyp)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshMissingTyp))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshGenericJwtTyp))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshWithAccessTyp))
    }

    @Test
    fun `clock skew leeway of 30s applies to exp, nbf, and iat and rejects tokens missing exp`() {
        val kp = newKeyPair()
        val now = Instant.parse("2030-01-02T03:04:05Z")
        val manager = newManager(keyId = "v1", keyPair = kp, clock = Clock.fixed(now, ZoneOffset.UTC))

        val accessWithinExpLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now.minusSeconds(120),
                notBefore = now.minusSeconds(120),
                expiresAt = now.minusSeconds(29),
            )
        val accessAtExactExpBoundary =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now.minusSeconds(120),
                notBefore = now.minusSeconds(120),
                expiresAt = now.minusSeconds(30),
            )
        val accessPastExpLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now.minusSeconds(120),
                notBefore = now.minusSeconds(120),
                expiresAt = now.minusSeconds(31),
            )
        val refreshAtExactExpBoundary =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                issuedAt = now.minusSeconds(120),
                notBefore = now.minusSeconds(120),
                expiresAt = now.minusSeconds(30),
            )
        val refreshPastExpLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                issuedAt = now.minusSeconds(120),
                notBefore = now.minusSeconds(120),
                expiresAt = now.minusSeconds(31),
            )
        val accessWithinNbfLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now,
                notBefore = now.plusSeconds(29),
                expiresAt = now.plusSeconds(600),
            )
        val accessAtExactNbfBoundary =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now,
                notBefore = now.plusSeconds(30),
                expiresAt = now.plusSeconds(600),
            )
        val accessPastNbfLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now,
                notBefore = now.plusSeconds(31),
                expiresAt = now.plusSeconds(600),
            )
        val accessWithinIatLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now.plusSeconds(29),
                notBefore = now,
                expiresAt = now.plusSeconds(600),
            )
        val accessAtExactIatBoundary =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now.plusSeconds(30),
                notBefore = now,
                expiresAt = now.plusSeconds(600),
            )
        val accessPastIatLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now.plusSeconds(31),
                notBefore = now,
                expiresAt = now.plusSeconds(600),
            )
        val refreshPastIatLeeway =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                issuedAt = now.plusSeconds(31),
                notBefore = now,
                expiresAt = now.plusSeconds(600),
            )
        val missingExpAccess =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_ACCESS,
                issuedAt = now,
                notBefore = now,
                expiresAt = null,
            )

        assertEquals(
            1L,
            manager.accessTokenVerifier
                .verify(accessWithinExpLeeway)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertFailsToVerifyAsAccessToken(manager, accessAtExactExpBoundary)
        assertFailsToVerifyAsAccessToken(manager, accessPastExpLeeway)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshAtExactExpBoundary))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshPastExpLeeway))
        assertEquals(
            1L,
            manager.accessTokenVerifier
                .verify(accessWithinNbfLeeway)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertEquals(
            1L,
            manager.accessTokenVerifier
                .verify(accessAtExactNbfBoundary)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertFailsToVerifyAsAccessToken(manager, accessPastNbfLeeway)
        assertEquals(
            1L,
            manager.accessTokenVerifier
                .verify(accessWithinIatLeeway)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertEquals(
            1L,
            manager.accessTokenVerifier
                .verify(accessAtExactIatBoundary)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertFailsToVerifyAsAccessToken(manager, accessPastIatLeeway)
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(refreshPastIatLeeway))
        assertFailsToVerifyAsAccessToken(manager, missingExpAccess)
    }

    @Test
    fun `hashing a token for storage is deterministic and collision-resistant between distinct tokens`() {
        val manager = newManager()
        val tokenA = manager.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token
        val tokenB = manager.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token

        val hashA = manager.hashTokenForStorage(tokenA)
        assertEquals(64, hashA.length)
        assertTrue(hashA.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(hashA, manager.hashTokenForStorage(tokenA))
        assertNotEquals(hashA, manager.hashTokenForStorage(tokenB))
    }

    @Test
    fun `hashTokenForStorage uses independent HMAC key and survives Ed25519 JWT kid rotation`() {
        val kp1 = newKeyPair()
        val kp2 = newKeyPair()
        val tokenHashKey1 = UUID.randomUUID().toString()
        val tokenHashKey2 = UUID.randomUUID().toString()
        val rawToken = "opaque-token-${UUID.randomUUID()}"

        val managerV1 =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp1.private,
                verificationKeys = mapOf("v1" to kp1.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = tokenHashKey1,
            )
        val managerV2 =
            JwtTokenManager(
                activeKeyId = "v2",
                signingPrivateKey = kp2.private,
                verificationKeys = mapOf("v1" to kp1.public, "v2" to kp2.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = tokenHashKey1,
            )
        val managerDifferentHashKey =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp1.private,
                verificationKeys = mapOf("v1" to kp1.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = tokenHashKey2,
            )

        assertEquals(managerV1.hashTokenForStorage(rawToken), managerV2.hashTokenForStorage(rawToken))
        assertNotEquals(
            managerV1.hashTokenForStorage(rawToken),
            managerDifferentHashKey.hashTokenForStorage(rawToken),
        )
    }

    @Test
    fun `a token signed for a different audience or issuer or without token type is rejected`() {
        val kp = newKeyPair()
        val manager = newManager(keyId = "v1", keyPair = kp)

        val wrongAudience =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                audience = "someone-elses-audience",
            )
        val wrongIssuer =
            craftEd25519Token(
                keyPair = kp,
                kid = "v1",
                type = AuthConstants.TOKEN_TYPE_REFRESH,
                issuer = "someone-else",
            )
        val noType =
            JWT
                .create()
                .withKeyId("v1")
                .withAudience(TEST_AUDIENCE)
                .withIssuer(TEST_ISSUER)
                .withClaim(AuthConstants.CLAIM_USER_ID, 1)
                .withExpiresAt(Instant.now().plus(1, ChronoUnit.HOURS))
                .sign(Ed25519JwtAlgorithm(kp.private, mapOf("v1" to kp.public)))

        assertNull(manager.verifyAndGetUserIdFromRefreshToken(wrongAudience))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(wrongIssuer))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(noType))
    }

    @Test
    fun `tampering with the payload segment is rejected, not just the signature`() {
        val manager = newManager()
        val token = manager.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token
        val parts = token.split(".")
        check(parts.size == 3) { "expected a header.payload.signature JWT" }
        val tamperedPayload = parts[1].dropLast(1) + if (parts[1].last() == 'A') 'B' else 'A'
        val tampered = listOf(parts[0], tamperedPayload, parts[2]).joinToString(".")

        assertNull(manager.verifyAndGetUserIdFromRefreshToken(tampered))
    }

    @Test
    fun `Ed25519KeyCodec decodes Base64 and PEM keys, validates pairs, and parses verification keys`() {
        val kp1 = newKeyPair()
        val kp2 = newKeyPair()
        val privB64 = Ed25519KeyCodec.encodePrivateKeyBase64(kp1.private)
        val pubB64 = Ed25519KeyCodec.encodePublicKeyBase64(kp1.public)
        val privPemBody = privB64.chunked(32).joinToString("""\n""")
        val privPem = """-----BEGIN PRIVATE KEY-----\n$privPemBody\n-----END PRIVATE KEY-----"""
        val pubPem =
            listOf(
                "-----BEGIN PUBLIC KEY-----",
                pubB64.chunked(32).joinToString("\n"),
                "-----END PUBLIC KEY-----",
            ).joinToString("\n")

        assertTrue(
            Ed25519KeyCodec.verifyKeyPairMatch(
                Ed25519KeyCodec.decodePrivateKey(privB64),
                Ed25519KeyCodec.decodePublicKey(pubB64),
            ),
        )
        assertTrue(
            Ed25519KeyCodec.verifyKeyPairMatch(
                Ed25519KeyCodec.decodePrivateKey(privPem),
                Ed25519KeyCodec.decodePublicKey(pubPem),
            ),
        )
        assertFalse(Ed25519KeyCodec.verifyKeyPairMatch(kp1.private, kp2.public))

        val parsed =
            Ed25519KeyCodec.parseVerificationPublicKeys(
                "v1=$pubB64, v2=${Ed25519KeyCodec.encodePublicKeyBase64(kp2.public)}",
            )
        assertEquals(setOf("v1", "v2"), parsed.keys)
        assertTrue(Ed25519KeyCodec.parseVerificationPublicKeys("   ").isEmpty())

        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.decodePrivateKey(pubPem) }
        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.decodePublicKey(privPem) }
        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.parseVerificationPublicKeys("v1") }
        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.parseVerificationPublicKeys("=abc") }
        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.parseVerificationPublicKeys("v1=") }
        assertFailsWith<IllegalArgumentException> {
            Ed25519KeyCodec.parseVerificationPublicKeys("v1=$pubB64,v1=$pubB64")
        }
        assertFailsWith<IllegalArgumentException> {
            Ed25519KeyCodec.decodePublicKey(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)))
        }
    }

    @Test
    fun `JwtTokenManager fromConfig supports Ed25519 rotation and local secret fallback`() {
        val kp1 = newKeyPair()
        val kp2 = newKeyPair()
        val now = Instant.now()
        val v1Manager = newManager(keyId = "v1", keyPair = kp1)
        val v1Access = v1Manager.generateAccessToken(9L, "BUYER", "fam-9", now)

        val config =
            AppConfig.Jwt(
                keyId = "v2",
                privateKey = Ed25519KeyCodec.encodePrivateKeyBase64(kp2.private),
                publicKey = Ed25519KeyCodec.encodePublicKeyBase64(kp2.public),
                verificationPublicKeys = "v1=${Ed25519KeyCodec.encodePublicKeyBase64(kp1.public)}",
                issuer = TEST_ISSUER,
                audience = TEST_AUDIENCE,
            )
        val tokenHashKey = UUID.randomUUID().toString()
        val rotatedFromConfig =
            JwtTokenManager.fromConfig(
                jwt = config,
                tokenHashKey = tokenHashKey,
                runtimeEnvironment = "local",
            )
        val v2Access = rotatedFromConfig.generateAccessToken(10L, "VENDOR", "fam-10", now)

        assertEquals(
            9L,
            rotatedFromConfig.accessTokenVerifier
                .verify(v1Access)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )
        assertEquals("v2", JWT.decode(v2Access).keyId)
        assertEquals(
            10L,
            rotatedFromConfig.accessTokenVerifier
                .verify(v2Access)
                .getClaim(AuthConstants.CLAIM_USER_ID)
                .asLong(),
        )

        val fallback =
            JwtTokenManager.fromConfig(
                jwt =
                    AppConfig.Jwt(
                        secret = UUID.randomUUID().toString(),
                        issuer = TEST_ISSUER,
                        audience = TEST_AUDIENCE,
                    ),
                tokenHashKey = tokenHashKey,
                runtimeEnvironment = "local",
            )
        val localToken = fallback.generateAccessToken(11L, "BUYER", "fam-11", now)
        assertEquals("local-v1", JWT.decode(localToken).keyId)

        assertFailsWith<IllegalArgumentException> {
            newManager(keyId = "v1", keyPair = kp1, verificationKeys = mapOf("v1" to kp2.public))
        }
        assertFailsWith<IllegalArgumentException> {
            newManager(keyId = "v1", keyPair = kp1, verificationKeys = mapOf("v2" to kp1.public))
        }
        assertFailsWith<IllegalArgumentException> {
            newManager(keyId = " v1", keyPair = kp1)
        }
        assertFailsWith<IllegalArgumentException> {
            newManager(keyId = "v1", keyPair = kp1, tokenHashKey = "")
        }
        assertFailsWith<IllegalArgumentException> {
            newManager(keyId = "v1", keyPair = kp1, tokenHashKey = "   ")
        }
        assertFailsWith<IllegalArgumentException> {
            JwtTokenManager.fromConfig(
                jwt = config.copy(keyId = "v2 "),
                tokenHashKey = tokenHashKey,
                runtimeEnvironment = "local",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            JwtTokenManager(secret = "   ", audience = TEST_AUDIENCE, issuer = TEST_ISSUER)
        }
        assertFailsWith<IllegalArgumentException> {
            JwtTokenManager.fromConfig(jwt = config, tokenHashKey = "", runtimeEnvironment = "local")
        }
        assertFailsWith<IllegalArgumentException> {
            JwtTokenManager.fromConfig(jwt = config, tokenHashKey = "   ", runtimeEnvironment = "local")
        }
        assertFailsWith<IllegalStateException> {
            JwtTokenManager.fromConfig(
                jwt = config.copy(privateKey = "", publicKey = "", secret = UUID.randomUUID().toString()),
                tokenHashKey = tokenHashKey,
                runtimeEnvironment = "production",
            )
        }
    }

    @Test
    fun `candidateTokenHashesForLookup returns active hash plus deduplicated previous rotation hashes`() {
        val kp = newKeyPair()
        val activeKey = UUID.randomUUID().toString()
        val prevKey1 = UUID.randomUUID().toString()
        val prevKey2 = UUID.randomUUID().toString()
        val rawToken = "opaque-${UUID.randomUUID()}"

        val activeOnly =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp.private,
                verificationKeys = mapOf("v1" to kp.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = activeKey,
            )
        val prev1Only =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp.private,
                verificationKeys = mapOf("v1" to kp.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = prevKey1,
            )
        val prev2Only =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp.private,
                verificationKeys = mapOf("v1" to kp.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = prevKey2,
            )
        val rotated =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp.private,
                verificationKeys = mapOf("v1" to kp.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = activeKey,
                previousTokenHashKeys = listOf(prevKey1, activeKey, prevKey2, prevKey1),
            )

        assertEquals(
            listOf(activeOnly.hashTokenForStorage(rawToken)),
            activeOnly.candidateTokenHashesForLookup(rawToken),
        )
        assertEquals(
            listOf(
                activeOnly.hashTokenForStorage(rawToken),
                prev1Only.hashTokenForStorage(rawToken),
                prev2Only.hashTokenForStorage(rawToken),
            ),
            rotated.candidateTokenHashesForLookup(rawToken),
        )
        assertFailsWith<IllegalArgumentException> {
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = kp.private,
                verificationKeys = mapOf("v1" to kp.public),
                audience = TEST_AUDIENCE,
                issuer = TEST_ISSUER,
                tokenHashKey = activeKey,
                previousTokenHashKeys = listOf("   "),
            )
        }
    }

    private fun craftEd25519Token(
        keyPair: KeyPair,
        kid: String?,
        type: String,
        audience: String = TEST_AUDIENCE,
        issuer: String = TEST_ISSUER,
        issuedAt: Instant = Instant.now(),
        notBefore: Instant = issuedAt,
        expiresAt: Instant? = Instant.now().plus(1, ChronoUnit.HOURS),
        userId: Long = 1L,
        extraHeaders: Map<String, Any> = emptyMap(),
        joseTypOverride: String? = null,
        includeTypHeader: Boolean = true,
    ): String {
        val defaultJoseTyp =
            if (type == AuthConstants.TOKEN_TYPE_ACCESS) {
                JwtTokenManager.ACCESS_TOKEN_JOSE_TYP
            } else {
                JwtTokenManager.REFRESH_TOKEN_JOSE_TYP
            }
        val headers =
            buildMap {
                if (includeTypHeader) {
                    put("typ", joseTypOverride ?: defaultJoseTyp)
                }
                putAll(extraHeaders)
            }
        val builder =
            JWT
                .create()
                .withHeader(headers)
                .withAudience(audience)
                .withIssuer(issuer)
                .withIssuedAt(issuedAt)
                .withNotBefore(notBefore)
                .withClaim(AuthConstants.CLAIM_USER_ID, userId)
                .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, type)
        kid?.let(builder::withKeyId)
        expiresAt?.let(builder::withExpiresAt)
        return builder.sign(Ed25519JwtAlgorithm(keyPair.private, mapOf((kid ?: "v1") to keyPair.public)))
    }

    private fun assertFailsToVerifyAsAccessToken(
        manager: JwtTokenManager,
        token: String,
    ) {
        assertFailsWith<JWTVerificationException> {
            manager.accessTokenVerifier.verify(token)
        }
    }

    private companion object {
        const val TEST_AUDIENCE = "unit-test-audience"
        const val TEST_ISSUER = "unit-test-issuer"
    }
}
