/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.AppResult
import kotlinx.serialization.json.JsonObject
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat

private const val ALGORITHM_EC = "EC"
private const val ALGORITHM_ED25519 = "Ed25519"
private const val CURVE_P256_NAME = "secp256r1"
private const val JWK_TYPE_EC = ALGORITHM_EC
private const val JWK_TYPE_OKP = "OKP"
private const val JWK_CURVE_P256 = "P-256"
private const val JWK_CURVE_ED25519 = ALGORITHM_ED25519
private const val ED25519_PUBLIC_KEY_BYTES = 32
private const val P256_COORDINATE_BYTES = 32
private const val SHA256_ALGORITHM = "SHA-256"

// Fixed 12-byte RFC 8410 SubjectPublicKeyInfo prefix for raw 32-byte Ed25519 public keys.
private val ED25519_SPKI_PREFIX: ByteArray = HexFormat.of().parseHex("302a300506032b6570032100")
private val OKP_ALLOWED_KEYS = setOf("kty", "crv", "x")
private val EC_ALLOWED_KEYS = setOf("kty", "crv", "x", "y")
private val BASE64_URL_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private val BASE64_URL_DECODER: Base64.Decoder = Base64.getUrlDecoder()
private val THREE: BigInteger = BigInteger.valueOf(3L)

private val P256_SPEC: ECParameterSpec by lazy {
    AlgorithmParameters
        .getInstance(ALGORITHM_EC)
        .apply { init(ECGenParameterSpec(CURVE_P256_NAME)) }
        .getParameterSpec(ECParameterSpec::class.java)
}

/** Supported asymmetric JWS algorithms for RFC 9449 DPoP proofs. */
enum class DpopKeyAlgorithm(
    val joseAlg: String,
    val jcaSignatureAlgorithm: String,
) {
    EDDSA(joseAlg = "EdDSA", jcaSignatureAlgorithm = ALGORITHM_ED25519),
    ES256(joseAlg = "ES256", jcaSignatureAlgorithm = "SHA256withECDSAinP1363Format"),
}

/** Validated public JWK paired with its RFC 7638 SHA-256 thumbprint (`jkt`). */
data class ParsedDpopJwk(
    val keyAlgorithm: DpopKeyAlgorithm,
    val publicKey: PublicKey,
    val jkt: String,
)

/**
 * Parses public-only `OKP`/`Ed25519` and `EC`/`P-256` JWKs with strict parameter allowlisting
 * and computes RFC 7638 SHA-256 JWK thumbprints (`jkt`) using pure JDK 21 cryptography.
 */
object JwkThumbprintCodec {
    internal val p256Order: BigInteger
        get() = P256_SPEC.order

    /** Validates [jwk] as a public key and computes its RFC 7638 SHA-256 thumbprint. */
    fun parseAndComputeThumbprint(jwk: JsonObject): AppResult<ParsedDpopJwk, String> =
        when (jwk.stringFieldOrNull("kty")) {
            JWK_TYPE_OKP -> parseOkpEd25519(jwk)
            JWK_TYPE_EC -> parseEcP256(jwk)
            else -> AppResult.Error("Unsupported or missing JWK kty")
        }

    /** Computes only the RFC 7638 SHA-256 thumbprint for a validated public [jwk]. */
    fun computeThumbprint(jwk: JsonObject): AppResult<String, String> = parseAndComputeThumbprint(jwk).map { it.jkt }

    internal fun decodeBase64UrlNoPad(encoded: String): ByteArray? {
        if (encoded.isEmpty() || '=' in encoded) return null
        val decoded =
            try {
                BASE64_URL_DECODER.decode(encoded)
            } catch (_: IllegalArgumentException) {
                null
            }
        return decoded?.takeIf { BASE64_URL_ENCODER.encodeToString(it) == encoded }
    }

    internal fun encodeBase64UrlNoPad(bytes: ByteArray): String = BASE64_URL_ENCODER.encodeToString(bytes)

    internal fun sha256Base64Url(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance(SHA256_ALGORITHM).digest(bytes)
        return encodeBase64UrlNoPad(digest)
    }
}

private fun parseOkpEd25519(jwk: JsonObject): AppResult<ParsedDpopJwk, String> {
    if (jwk.keys != OKP_ALLOWED_KEYS) {
        return AppResult.Error("OKP JWK must contain only public parameters kty, crv, and x")
    }
    if (jwk.stringFieldOrNull("crv") != JWK_CURVE_ED25519) {
        return AppResult.Error("Unsupported OKP JWK curve")
    }
    val xEncoded = jwk.stringFieldOrNull("x") ?: return AppResult.Error("Missing OKP JWK x parameter")
    val xBytes =
        JwkThumbprintCodec.decodeBase64UrlNoPad(xEncoded)
            ?: return AppResult.Error("Malformed OKP JWK x base64url")
    if (xBytes.size != ED25519_PUBLIC_KEY_BYTES) {
        return AppResult.Error("Ed25519 JWK x must decode to 32 bytes")
    }

    val spkiBytes = ByteArray(ED25519_SPKI_PREFIX.size + xBytes.size)
    ED25519_SPKI_PREFIX.copyInto(spkiBytes, destinationOffset = 0)
    xBytes.copyInto(spkiBytes, destinationOffset = ED25519_SPKI_PREFIX.size)

    val publicKey =
        try {
            KeyFactory.getInstance(ALGORITHM_ED25519).generatePublic(X509EncodedKeySpec(spkiBytes))
        } catch (_: GeneralSecurityException) {
            null
        } ?: return AppResult.Error("Invalid Ed25519 JWK public key")

    val canonicalJson = """{"crv":"Ed25519","kty":"OKP","x":"$xEncoded"}"""
    val jkt = JwkThumbprintCodec.sha256Base64Url(canonicalJson.toByteArray(StandardCharsets.UTF_8))
    return AppResult.Success(ParsedDpopJwk(DpopKeyAlgorithm.EDDSA, publicKey, jkt))
}

private fun parseEcP256(jwk: JsonObject): AppResult<ParsedDpopJwk, String> =
    extractEcP256Coordinates(jwk).flatMap { coords ->
        val x = BigInteger(1, coords.xBytes)
        val y = BigInteger(1, coords.yBytes)
        if (!isValidP256Point(x, y)) {
            return@flatMap AppResult.Error("EC JWK point is not on the P-256 curve")
        }
        val publicKey =
            buildEcP256PublicKeyOrNull(x, y)
                ?: return@flatMap AppResult.Error("Invalid EC P-256 JWK public key")
        val canonicalJson = """{"crv":"P-256","kty":"EC","x":"${coords.xEncoded}","y":"${coords.yEncoded}"}"""
        val jkt = JwkThumbprintCodec.sha256Base64Url(canonicalJson.toByteArray(StandardCharsets.UTF_8))
        AppResult.Success(ParsedDpopJwk(DpopKeyAlgorithm.ES256, publicKey, jkt))
    }

private fun buildEcP256PublicKeyOrNull(
    x: BigInteger,
    y: BigInteger,
): PublicKey? =
    try {
        KeyFactory.getInstance(ALGORITHM_EC).generatePublic(ECPublicKeySpec(ECPoint(x, y), P256_SPEC))
    } catch (_: GeneralSecurityException) {
        null
    }

private data class EcP256Coordinates(
    val xEncoded: String,
    val yEncoded: String,
    val xBytes: ByteArray,
    val yBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)
}

private fun extractEcP256Coordinates(jwk: JsonObject): AppResult<EcP256Coordinates, String> {
    if (jwk.keys != EC_ALLOWED_KEYS || jwk.stringFieldOrNull("crv") != JWK_CURVE_P256) {
        return AppResult.Error("Invalid EC P-256 JWK parameters or curve")
    }
    val xEncoded = jwk.stringFieldOrNull("x")
    val yEncoded = jwk.stringFieldOrNull("y")
    val xBytes = xEncoded?.let(JwkThumbprintCodec::decodeBase64UrlNoPad)
    val yBytes = yEncoded?.let(JwkThumbprintCodec::decodeBase64UrlNoPad)
    val hasValidX = xEncoded != null && xBytes != null && xBytes.size == P256_COORDINATE_BYTES
    val hasValidY = yEncoded != null && yBytes != null && yBytes.size == P256_COORDINATE_BYTES
    return if (hasValidX && hasValidY) {
        AppResult.Success(EcP256Coordinates(xEncoded, yEncoded, xBytes, yBytes))
    } else {
        AppResult.Error("P-256 JWK coordinates must each be valid 32-byte base64url values")
    }
}

private fun isValidP256Point(
    x: BigInteger,
    y: BigInteger,
): Boolean {
    val curve = P256_SPEC.curve
    val field = curve.field ?: error("P-256 curve missing field")
    val prime = (field as ECFieldFp).p
    if (!x.isInField(prime) || !y.isInField(prime)) return false
    if (x == BigInteger.ZERO && y == BigInteger.ZERO) return false
    val lhs = y.modPow(BigInteger.TWO, prime)
    val xCubed = x.modPow(THREE, prime)
    val rhs = xCubed.add(curve.a.multiply(x)).add(curve.b).mod(prime)
    return lhs == rhs
}

private fun BigInteger.isInField(prime: BigInteger): Boolean = this >= BigInteger.ZERO && this < prime
