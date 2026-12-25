/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.security

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import com.mozgobolt.core.data.security.Ed25519KeyCodec
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.observability.AuditSourceIpHasher
import com.mozgobolt.feature.user.data.security.UserEmailTokenCipherI
import com.mozgobolt.feature.user.domain.model.UserEmailType
import com.mozgobolt.feature.user.domain.model.userEmailOutboxEncryptionContext
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WycheproofCryptoVectorsTest {
    private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val base64UrlDecoder = Base64.getUrlDecoder()

    private fun fixedClock(now: Instant = Instant.parse("2026-06-15T12:00:00Z")): Clock =
        Clock.fixed(now, ZoneOffset.UTC)

    private fun newManager(
        keyId: String = "v1",
        keyPair: KeyPair = Ed25519KeyCodec.generateKeyPair(),
        verificationKeys: Map<String, java.security.PublicKey> = mapOf(keyId to keyPair.public),
        clock: Clock = fixedClock(),
        tokenHashKey: String = UUID.randomUUID().toString(),
        previousTokenHashKeys: List<String> = emptyList(),
    ): JwtTokenManager =
        JwtTokenManager(
            activeKeyId = keyId,
            signingPrivateKey = keyPair.private,
            verificationKeys = verificationKeys,
            audience = "wycheproof-audience",
            issuer = "wycheproof-issuer",
            clock = clock,
            tokenHashKey = tokenHashKey,
            previousTokenHashKeys = previousTokenHashKeys,
        )

    @Test
    fun `jwt rejects alg none and HS256 public-key confusion vectors`() {
        val keyPair = Ed25519KeyCodec.generateKeyPair()
        val now = Instant.parse("2026-06-15T12:00:00Z")
        val manager = newManager(keyPair = keyPair, clock = fixedClock(now))
        val validAccess = manager.generateAccessToken(1L, "BUYER", "fam-1", now)
        val validRefresh = manager.generateRefreshToken(1L, now).token

        val unsignedAccessHeader =
            base64UrlEncoder.encodeToString(
                """{"alg":"none","typ":"${JwtTokenManager.ACCESS_TOKEN_JOSE_TYP}","kid":"v1"}""".toByteArray(),
            )
        val unsignedRefreshHeader =
            base64UrlEncoder.encodeToString(
                """{"alg":"none","typ":"${JwtTokenManager.REFRESH_TOKEN_JOSE_TYP}","kid":"v1"}""".toByteArray(),
            )
        val unsignedAccess = "$unsignedAccessHeader.${validAccess.split('.')[1]}."
        val unsignedRefresh = "$unsignedRefreshHeader.${validRefresh.split('.')[1]}."

        assertFailsWith<JWTVerificationException> { manager.accessTokenVerifier.verify(unsignedAccess) }
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(unsignedRefresh))

        val hmacWithEdPublicKey = Algorithm.HMAC256(keyPair.public.encoded)
        val confusedAccess =
            JWT
                .create()
                .withHeader(mapOf("typ" to JwtTokenManager.ACCESS_TOKEN_JOSE_TYP))
                .withKeyId("v1")
                .withAudience("wycheproof-audience")
                .withIssuer("wycheproof-issuer")
                .withIssuedAt(now)
                .withNotBefore(now)
                .withExpiresAt(now.plusSeconds(300))
                .withClaim("userId", 1L)
                .withClaim("role", "BUYER")
                .withClaim("sid", "fam-1")
                .withClaim("type", "access")
                .sign(hmacWithEdPublicKey)
        val confusedRefresh =
            JWT
                .create()
                .withHeader(mapOf("typ" to JwtTokenManager.REFRESH_TOKEN_JOSE_TYP))
                .withKeyId("v1")
                .withAudience("wycheproof-audience")
                .withIssuer("wycheproof-issuer")
                .withIssuedAt(now)
                .withNotBefore(now)
                .withExpiresAt(now.plusSeconds(300))
                .withClaim("userId", 1L)
                .withClaim("type", "refresh")
                .sign(hmacWithEdPublicKey)

        assertFailsWith<JWTVerificationException> { manager.accessTokenVerifier.verify(confusedAccess) }
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(confusedRefresh))
    }

    @Test
    fun `jwt rejects wrong kid, bit-flipped, truncated, and extended signatures`() {
        val keyPair = Ed25519KeyCodec.generateKeyPair()
        val rogueKeyPair = Ed25519KeyCodec.generateKeyPair()
        val now = Instant.parse("2026-06-15T12:00:00Z")
        val manager = newManager(keyPair = keyPair, clock = fixedClock(now))
        val rogueManager = newManager(keyId = "v1", keyPair = rogueKeyPair, clock = fixedClock(now))
        val unknownKidManager = newManager(keyId = "v99", keyPair = keyPair, clock = fixedClock(now))

        val accessToken = manager.generateAccessToken(7L, "VENDOR", "fam-7", now)
        val refreshToken = manager.generateRefreshToken(7L, now).token

        assertFailsWith<JWTVerificationException> {
            manager.accessTokenVerifier.verify(rogueManager.generateAccessToken(7L, "VENDOR", "fam-7", now))
        }
        assertFailsWith<JWTVerificationException> {
            manager.accessTokenVerifier.verify(unknownKidManager.generateAccessToken(7L, "VENDOR", "fam-7", now))
        }
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(rogueManager.generateRefreshToken(7L, now).token))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(unknownKidManager.generateRefreshToken(7L, now).token))

        val accessSig = base64UrlDecoder.decode(accessToken.split('.')[2])
        val refreshSig = base64UrlDecoder.decode(refreshToken.split('.')[2])
        val bitFlipPositions = listOf(0, accessSig.size / 2, accessSig.lastIndex)
        for (pos in bitFlipPositions) {
            val flippedAccess = replaceSignature(accessToken, accessSig.flipBitAt(pos))
            val flippedRefresh = replaceSignature(refreshToken, refreshSig.flipBitAt(pos))
            assertFailsWith<JWTVerificationException> { manager.accessTokenVerifier.verify(flippedAccess) }
            assertNull(manager.verifyAndGetUserIdFromRefreshToken(flippedRefresh))
        }

        val truncatedAccess = replaceSignature(accessToken, accessSig.copyOf(accessSig.size - 1))
        val truncatedRefresh = replaceSignature(refreshToken, refreshSig.copyOf(refreshSig.size / 2))
        val extendedAccess = replaceSignature(accessToken, accessSig + byteArrayOf(0x00))
        val extendedRefresh = replaceSignature(refreshToken, refreshSig + byteArrayOf(0x42, 0x7F))

        assertFailsWith<JWTVerificationException> { manager.accessTokenVerifier.verify(truncatedAccess) }
        assertFailsWith<JWTVerificationException> { manager.accessTokenVerifier.verify(extendedAccess) }
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(truncatedRefresh))
        assertNull(manager.verifyAndGetUserIdFromRefreshToken(extendedRefresh))
    }

    @Test
    fun `jwt rejects expired tokens and future nbf tokens beyond leeway`() {
        val keyPair = Ed25519KeyCodec.generateKeyPair()
        val issuedAt = Instant.parse("2026-06-15T12:00:00Z")
        val issuerManager = newManager(keyPair = keyPair, clock = fixedClock(issuedAt))
        val accessToken = issuerManager.generateAccessToken(5L, "BUYER", "fam-5", issuedAt)
        val refreshToken = issuerManager.generateRefreshToken(5L, issuedAt).token

        val leeway = JwtTokenManager.DEFAULT_CLOCK_SKEW_LEEWAY_SECONDS
        val pastAccessExpiry =
            newManager(
                keyPair = keyPair,
                clock = fixedClock(issuedAt.plusSeconds(15 * 60 + leeway + 2)),
            )
        val pastRefreshExpiry =
            newManager(
                keyPair = keyPair,
                clock = fixedClock(issuedAt.plusSeconds(7 * 86_400 + leeway + 2)),
            )
        val beforeNbf =
            newManager(
                keyPair = keyPair,
                clock = fixedClock(issuedAt.minusSeconds(leeway + 2)),
            )

        assertFailsWith<JWTVerificationException> { pastAccessExpiry.accessTokenVerifier.verify(accessToken) }
        assertNull(pastRefreshExpiry.verifyAndGetUserIdFromRefreshToken(refreshToken))
        assertFailsWith<JWTVerificationException> { beforeNbf.accessTokenVerifier.verify(accessToken) }
        assertNull(beforeNbf.verifyAndGetUserIdFromRefreshToken(refreshToken))
    }

    @Test
    fun `ed25519 key codec rejects malformed keys and mismatched pairs`() {
        val pairA = Ed25519KeyCodec.generateKeyPair()
        val pairB = Ed25519KeyCodec.generateKeyPair()

        assertFalse(Ed25519KeyCodec.verifyKeyPairMatch(pairA.private, pairB.public))
        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.decodePublicKey("   ") }
        assertFailsWith<IllegalArgumentException> { Ed25519KeyCodec.decodePrivateKey("not-valid-base64!!!") }
        assertFailsWith<IllegalArgumentException> {
            val truncated = pairA.public.encoded.copyOf(8)
            Ed25519KeyCodec.decodePublicKey(Base64.getEncoder().encodeToString(truncated))
        }
        assertFailsWith<IllegalArgumentException> {
            Ed25519KeyCodec.decodePublicKey("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----")
        }
    }

    @Test
    fun `email outbox aes-gcm cipher rejects tampered ciphertext, tag, truncation, aad, kid, and garbage`() {
        val masterKey = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val otherKey = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val cipher =
            UserEmailTokenCipherI(
                activeKeyId = "v1",
                activeKeyMaterial = masterKey,
                decryptionKeys = mapOf("v1" to masterKey, "v2" to otherKey),
            )
        val plaintext = "secret-outbox-token-${UUID.randomUUID()}"
        val context = userEmailOutboxEncryptionContext(101L, UserEmailType.VERIFICATION, "hash-101")
        val envelope = cipher.encrypt(plaintext, context)
        val parts = envelope.split(':')
        val rawPayload = base64UrlDecoder.decode(parts[2])

        // Layout: 16B salt | 12B nonce | ciphertext (>= 1B) | 16B GCM auth tag
        val ciphertextIndex = 16 + 12
        val tagIndex = rawPayload.size - 16

        val flippedCiphertext = replaceEnvelopePayload(parts, rawPayload.flipBitAt(ciphertextIndex))
        val flippedTag = replaceEnvelopePayload(parts, rawPayload.flipBitAt(tagIndex))
        val truncatedTag = replaceEnvelopePayload(parts, rawPayload.copyOf(rawPayload.size - 4))
        val truncatedToHeader = replaceEnvelopePayload(parts, rawPayload.copyOf(16 + 12 + 16))

        assertFailsWith<AEADBadTagException> { cipher.decrypt(flippedCiphertext, context) }
        assertFailsWith<AEADBadTagException> { cipher.decrypt(flippedTag, context) }
        assertFailsWith<GeneralSecurityException> { cipher.decrypt(truncatedTag, context) }
        assertFailsWith<IllegalArgumentException> { cipher.decrypt(truncatedToHeader, context) }

        val wrongRowContext = userEmailOutboxEncryptionContext(102L, UserEmailType.VERIFICATION, "hash-101")
        val wrongTypeContext = userEmailOutboxEncryptionContext(101L, UserEmailType.PASSWORD_RESET, "hash-101")
        assertFailsWith<AEADBadTagException> { cipher.decrypt(envelope, wrongRowContext) }
        assertFailsWith<AEADBadTagException> { cipher.decrypt(envelope, wrongTypeContext) }

        val unknownKid = "v2:v99:${parts[2]}"
        val wrongKnownKid = "v2:v2:${parts[2]}"
        assertFailsWith<IllegalArgumentException> { cipher.decrypt(unknownKid, context) }
        assertFailsWith<AEADBadTagException> { cipher.decrypt(wrongKnownKid, context) }

        val garbageVectors = listOf("", "v1:v1:abc", "v2:v1:not!base64!", "v2:v1:", "plain")
        for (garbage in garbageVectors) {
            val ex = assertFailsWith<IllegalArgumentException> { cipher.decrypt(garbage, context) }
            assertFalse((ex.message ?: "").contains(plaintext))
        }
    }

    @Test
    fun `token and audit source ip hashers preserve rotation, domain separation, and constant-time equality`() {
        val sharedKey = UUID.randomUUID().toString()
        val previousKey = UUID.randomUUID().toString()
        val rotatedManager = newManager(tokenHashKey = sharedKey, previousTokenHashKeys = listOf(previousKey))
        val oldManager = newManager(tokenHashKey = previousKey)
        val ipHasher = AuditSourceIpHasher(sharedKey)

        val sampleInput = "opaque-${UUID.randomUUID()}"
        val otherInput = "opaque-${UUID.randomUUID()}"

        val activeDigest = rotatedManager.hashTokenForStorage(sampleInput)
        val oldDigest = oldManager.hashTokenForStorage(sampleInput)
        val ipDigest = ipHasher.hash(sampleInput)
        val rawHmac = rawHmacSha256Hex(sharedKey, sampleInput)

        assertEquals(64, activeDigest.length)
        assertEquals(64, ipDigest.length)
        assertTrue(activeDigest.all { ch -> ch in '0'..'9' || ch in 'a'..'f' })
        assertNotEquals(activeDigest, rotatedManager.hashTokenForStorage(otherInput))
        assertNotEquals(ipDigest, ipHasher.hash(otherInput))
        assertNotEquals(activeDigest, ipDigest, "token and audit-IP domains must stay distinct")
        assertNotEquals(activeDigest, rawHmac, "token digest must be domain-separated")
        assertNotEquals(ipDigest, rawHmac, "audit IP digest must be domain-separated")

        val candidates = rotatedManager.candidateTokenHashesForLookup(sampleInput)
        assertEquals(listOf(activeDigest, oldDigest), candidates)

        assertTrue(
            MessageDigest.isEqual(
                activeDigest.toByteArray(Charsets.UTF_8),
                rotatedManager.hashTokenForStorage(sampleInput).toByteArray(Charsets.UTF_8),
            ),
        )
        assertFalse(
            MessageDigest.isEqual(
                activeDigest.toByteArray(Charsets.UTF_8),
                rotatedManager.hashTokenForStorage(otherInput).toByteArray(Charsets.UTF_8),
            ),
        )
    }

    private fun replaceSignature(
        token: String,
        newSignatureBytes: ByteArray,
    ): String {
        val parts = token.split('.')
        return "${parts[0]}.${parts[1]}.${base64UrlEncoder.encodeToString(newSignatureBytes)}"
    }

    private fun replaceEnvelopePayload(
        parts: List<String>,
        newPayload: ByteArray,
    ): String = "${parts[0]}:${parts[1]}:${base64UrlEncoder.encodeToString(newPayload)}"

    private fun ByteArray.flipBitAt(index: Int): ByteArray =
        copyOf().also { copy ->
            copy[index] = (copy[index].toInt() xor 0x01).toByte()
        }

    private fun rawHmacSha256Hex(
        key: String,
        input: String,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(input.toByteArray(Charsets.UTF_8)).toHexString()
    }
}
