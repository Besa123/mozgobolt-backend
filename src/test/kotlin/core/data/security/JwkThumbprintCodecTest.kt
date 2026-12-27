/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.AppResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class JwkThumbprintCodecTest {
    private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val p256Spec: ECParameterSpec by lazy {
        AlgorithmParameters
            .getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    @Test
    fun `parses Ed25519 OKP public JWK and computes RFC 7638 thumbprint`() {
        val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val rawPublicBytes = keyPair.public.encoded.copyOfRange(12, 44)
        val x = base64UrlEncoder.encodeToString(rawPublicBytes)
        val jwk =
            buildJsonObject {
                put("kty", "OKP")
                put("crv", "Ed25519")
                put("x", x)
            }

        val result = JwkThumbprintCodec.parseAndComputeThumbprint(jwk)
        val parsed = assertIs<AppResult.Success<ParsedDpopJwk>>(result).data
        assertEquals(DpopKeyAlgorithm.EDDSA, parsed.keyAlgorithm)
        assertContentEquals(keyPair.public.encoded, parsed.publicKey.encoded)

        val canonical = """{"crv":"Ed25519","kty":"OKP","x":"$x"}"""
        val expectedJkt =
            base64UrlEncoder.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8)),
            )
        assertEquals(expectedJkt, parsed.jkt)
        assertEquals(AppResult.Success(expectedJkt), JwkThumbprintCodec.computeThumbprint(jwk))
    }

    @Test
    fun `parses P-256 EC public JWK and computes RFC 7638 thumbprint`() {
        val keyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val ecPublicKey = keyPair.public as ECPublicKey
        val x = base64UrlEncoder.encodeToString(ecPublicKey.w.affineX.toUnsigned32Bytes())
        val y = base64UrlEncoder.encodeToString(ecPublicKey.w.affineY.toUnsigned32Bytes())
        val jwk =
            buildJsonObject {
                put("kty", "EC")
                put("crv", "P-256")
                put("x", x)
                put("y", y)
            }

        val result = JwkThumbprintCodec.parseAndComputeThumbprint(jwk)
        val parsed = assertIs<AppResult.Success<ParsedDpopJwk>>(result).data
        assertEquals(DpopKeyAlgorithm.ES256, parsed.keyAlgorithm)
        assertContentEquals(keyPair.public.encoded, parsed.publicKey.encoded)

        val canonical = """{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}"""
        val expectedJkt =
            base64UrlEncoder.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8)),
            )
        assertEquals(expectedJkt, parsed.jkt)
    }

    @Test
    fun `rejects private or unknown JWK parameters on OKP and EC keys`() {
        val edKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val edX = base64UrlEncoder.encodeToString(edKeyPair.public.encoded.copyOfRange(12, 44))
        val ecKeyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val ecPublicKey = ecKeyPair.public as ECPublicKey
        val ecX = base64UrlEncoder.encodeToString(ecPublicKey.w.affineX.toUnsigned32Bytes())
        val ecY = base64UrlEncoder.encodeToString(ecPublicKey.w.affineY.toUnsigned32Bytes())

        val forbiddenParams = listOf("d", "p", "q", "dp", "dq", "qi", "oth", "k", "alg", "use", "kid")
        val dummyValue = base64UrlEncoder.encodeToString(ByteArray(32) { 1 })
        for (param in forbiddenParams) {
            val okpWithExtra =
                JsonObject(
                    mapOf(
                        "kty" to JsonPrimitive("OKP"),
                        "crv" to JsonPrimitive("Ed25519"),
                        "x" to JsonPrimitive(edX),
                        param to JsonPrimitive(dummyValue),
                    ),
                )
            assertIs<AppResult.Error<String>>(
                JwkThumbprintCodec.parseAndComputeThumbprint(okpWithExtra),
                "OKP JWK must reject extra parameter '$param'",
            )

            val ecWithExtra =
                JsonObject(
                    mapOf(
                        "kty" to JsonPrimitive("EC"),
                        "crv" to JsonPrimitive("P-256"),
                        "x" to JsonPrimitive(ecX),
                        "y" to JsonPrimitive(ecY),
                        param to JsonPrimitive(dummyValue),
                    ),
                )
            assertIs<AppResult.Error<String>>(
                JwkThumbprintCodec.parseAndComputeThumbprint(ecWithExtra),
                "EC JWK must reject extra parameter '$param'",
            )
        }
    }

    @Test
    fun `rejects off-curve P-256 points, point at infinity, and out-of-field coordinates`() {
        val keyPair =
            KeyPairGenerator
                .getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val ecPublicKey = (keyPair.public ?: error("missing public key")) as ECPublicKey
        val curveField = p256Spec.curve.field ?: error("missing curve field")
        val prime = (curveField as ECFieldFp).p
        val x = ecPublicKey.w.affineX
        val yPlusOne = ecPublicKey.w.affineY.add(BigInteger.ONE)
        val offCurveY = yPlusOne.mod(prime)

        val offCurveJwk =
            buildJsonObject {
                put("kty", "EC")
                put("crv", "P-256")
                put("x", base64UrlEncoder.encodeToString(x.toUnsigned32Bytes()))
                put("y", base64UrlEncoder.encodeToString(offCurveY.toUnsigned32Bytes()))
            }
        assertIs<AppResult.Error<String>>(JwkThumbprintCodec.parseAndComputeThumbprint(offCurveJwk))

        val zeroBytes = base64UrlEncoder.encodeToString(ByteArray(32))
        val originJwk =
            buildJsonObject {
                put("kty", "EC")
                put("crv", "P-256")
                put("x", zeroBytes)
                put("y", zeroBytes)
            }
        assertIs<AppResult.Error<String>>(JwkThumbprintCodec.parseAndComputeThumbprint(originJwk))

        val primeBytes = base64UrlEncoder.encodeToString(prime.toUnsigned32Bytes())
        val outOfFieldJwk =
            buildJsonObject {
                put("kty", "EC")
                put("crv", "P-256")
                put("x", primeBytes)
                put("y", base64UrlEncoder.encodeToString(ecPublicKey.w.affineY.toUnsigned32Bytes()))
            }
        assertIs<AppResult.Error<String>>(JwkThumbprintCodec.parseAndComputeThumbprint(outOfFieldJwk))
    }

    @Test
    fun `rejects invalid coordinate lengths, padded base64url, non-canonical bits, and wrong types`() {
        val shortX = base64UrlEncoder.encodeToString(ByteArray(31) { 7 })
        val longX = base64UrlEncoder.encodeToString(ByteArray(33) { 7 })
        val validBytes = ByteArray(32) { 7 }
        val paddedX = Base64.getUrlEncoder().encodeToString(validBytes)
        // Non-canonical 43rd char: low 2 bits of 32-byte encoding must be 0; 'B' has low bits 01.
        val validUnpadded = base64UrlEncoder.encodeToString(validBytes)
        val nonCanonical = validUnpadded.dropLast(1) + 'B'

        for (badX in listOf(shortX, longX, paddedX, nonCanonical, "")) {
            val badOkp =
                buildJsonObject {
                    put("kty", "OKP")
                    put("crv", "Ed25519")
                    put("x", badX)
                }
            assertIs<AppResult.Error<String>>(JwkThumbprintCodec.parseAndComputeThumbprint(badOkp))
        }

        val numericX =
            buildJsonObject {
                put("kty", "OKP")
                put("crv", "Ed25519")
                put("x", 12_345)
            }
        assertIs<AppResult.Error<String>>(JwkThumbprintCodec.parseAndComputeThumbprint(numericX))

        val unsupportedCurve =
            buildJsonObject {
                put("kty", "EC")
                put("crv", "P-384")
                put("x", validUnpadded)
                put("y", validUnpadded)
            }
        assertIs<AppResult.Error<String>>(JwkThumbprintCodec.parseAndComputeThumbprint(unsupportedCurve))
    }

    private fun BigInteger.toUnsigned32Bytes(): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size == 33 && raw[0] == 0.toByte() -> raw.copyOfRange(1, 33)
            raw.size < 32 -> ByteArray(32 - raw.size) + raw
            else -> error("Coordinate exceeds 32 bytes")
        }
    }
}
