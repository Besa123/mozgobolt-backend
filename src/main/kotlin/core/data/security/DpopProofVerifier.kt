/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.DpopProofContext
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import com.mozgobolt.core.domain.security.DpopValidationResult
import com.mozgobolt.core.domain.security.DpopVerifier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.Signature
import java.time.Instant
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

private const val MAX_PROOF_LENGTH = 16_384
private const val JWS_PART_COUNT = 3
private const val SIGNATURE_BYTES = 64
private const val P256_SCALAR_BYTES = 32
private const val MAX_JTI_LENGTH = 128
private const val MAX_CLOCK_SKEW_SECONDS = 60L
private const val DPOP_JOSE_TYP = "dpop+jwt"
private val REPLAY_TTL = 180.seconds
private val FORBIDDEN_HEADER_PARAMS = setOf("jku", "x5u", "x5c", "crit")
private val SUPPORTED_JOSE_ALGS = setOf(DpopKeyAlgorithm.EDDSA.joseAlg, DpopKeyAlgorithm.ES256.joseAlg)

private data class VerifiedDpopProof(
    val jkt: String,
    val jti: String,
)

private data class CompactJws(
    val headerObj: JsonObject,
    val payloadObj: JsonObject,
    val signingInput: ByteArray,
    val signatureBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)
}

/**
 * Verifies RFC 9449 DPoP proof JWTs (`EdDSA`/`ES256`, RFC 7638 JWK thumbprints, request/token
 * bindings, and replay protection). The replay cache is queried only after all signature and
 * claim checks pass so forged proofs cannot poison victim `jti` entries.
 */
class DpopProofVerifier(
    private val replayCache: DpopReplayCache,
    private val nowProvider: () -> Instant = Instant::now,
) : DpopVerifier {
    override suspend fun verify(
        rawProofHeader: String?,
        context: DpopProofContext,
    ): DpopValidationResult {
        val verifiedProof =
            verifyProofWithoutReplay(
                rawProofHeader = rawProofHeader,
                context = context,
                now = nowProvider(),
            ).getOrElse { reason ->
                return DpopValidationResult.Invalid(reason)
            }
        return when (
            replayCache.markIfFresh(
                jkt = verifiedProof.jkt,
                jti = verifiedProof.jti,
                ttl = REPLAY_TTL,
            )
        ) {
            DpopReplayResult.Accepted -> DpopValidationResult.Valid(verifiedProof.jkt)
            DpopReplayResult.Replayed -> DpopValidationResult.Invalid("DPoP proof jti has already been used")
            DpopReplayResult.StoreUnavailable -> DpopValidationResult.ReplayStoreUnavailable
        }
    }
}

private fun verifyProofWithoutReplay(
    rawProofHeader: String?,
    context: DpopProofContext,
    now: Instant,
): AppResult<VerifiedDpopProof, String> =
    parseCompactJws(rawProofHeader).flatMap { jws ->
        verifyHeaderAndResolveKey(jws.headerObj).flatMap { parsedJwk ->
            if (!verifyCryptoSignature(jws, parsedJwk)) {
                AppResult.Error("Invalid DPoP proof signature")
            } else {
                verifyPayloadClaims(
                    payloadObj = jws.payloadObj,
                    context = context,
                    actualJkt = parsedJwk.jkt,
                    now = now,
                ).map { jti -> VerifiedDpopProof(jkt = parsedJwk.jkt, jti = jti) }
            }
        }
    }

private fun parseCompactJws(rawProofHeader: String?): AppResult<CompactJws, String> {
    val (headerB64, payloadB64, signatureB64) =
        splitValidJwsParts(rawProofHeader)
            ?: return AppResult.Error("Missing or malformed DPoP JWS structure")
    val headerBytes = JwkThumbprintCodec.decodeBase64UrlNoPad(headerB64)
    val payloadBytes = JwkThumbprintCodec.decodeBase64UrlNoPad(payloadB64)
    val signatureBytes = JwkThumbprintCodec.decodeBase64UrlNoPad(signatureB64)
    val isBodyMissing = headerBytes == null || payloadBytes == null
    if (isBodyMissing || signatureBytes == null) {
        return AppResult.Error("Malformed DPoP JWS base64url encoding")
    }
    val headerObj = decodeStrictDpopJsonObject(headerBytes)
    val payloadObj = decodeStrictDpopJsonObject(payloadBytes)
    return if (headerObj != null && payloadObj != null) {
        AppResult.Success(
            CompactJws(
                headerObj = headerObj,
                payloadObj = payloadObj,
                signingInput = "$headerB64.$payloadB64".toByteArray(StandardCharsets.US_ASCII),
                signatureBytes = signatureBytes,
            ),
        )
    } else {
        AppResult.Error("Malformed DPoP header or payload JSON")
    }
}

private fun splitValidJwsParts(rawProofHeader: String?): List<String>? {
    if (rawProofHeader.isNullOrBlank() || rawProofHeader.length > MAX_PROOF_LENGTH) return null
    return rawProofHeader.split('.', limit = JWS_PART_COUNT + 1).takeIf { it.size == JWS_PART_COUNT }
}

private fun verifyHeaderAndResolveKey(headerObj: JsonObject): AppResult<ParsedDpopJwk, String> {
    val headerError = validateJoseHeaderFields(headerObj)
    if (headerError != null) return AppResult.Error(headerError)
    val alg = headerObj.stringFieldOrNull("alg")
    val jwkObj = headerObj["jwk"] as? JsonObject ?: return AppResult.Error("Missing DPoP public jwk header")
    return JwkThumbprintCodec.parseAndComputeThumbprint(jwkObj).flatMap { parsedJwk ->
        if (parsedJwk.keyAlgorithm.joseAlg == alg) {
            AppResult.Success(parsedJwk)
        } else {
            AppResult.Error("DPoP JOSE alg does not match JWK key type")
        }
    }
}

private fun validateJoseHeaderFields(headerObj: JsonObject): String? =
    when {
        FORBIDDEN_HEADER_PARAMS.any { param -> param in headerObj } -> {
            "Forbidden JOSE header parameter in DPoP proof"
        }

        hasMalformedKidHeader(headerObj) -> {
            "Malformed DPoP kid header"
        }

        headerObj.stringFieldOrNull("typ") != DPOP_JOSE_TYP -> {
            "Invalid DPoP JOSE typ"
        }

        headerObj.stringFieldOrNull("alg") !in SUPPORTED_JOSE_ALGS -> {
            "Unsupported DPoP JOSE alg"
        }

        else -> {
            null
        }
    }

private fun hasMalformedKidHeader(headerObj: JsonObject): Boolean {
    if ("kid" !in headerObj) return false
    val kid = headerObj.stringFieldOrNull("kid") ?: return true
    return kid.isBlank() || kid.length > MAX_JTI_LENGTH || kid.any(Char::isISOControl)
}

private fun verifyCryptoSignature(
    jws: CompactJws,
    parsedJwk: ParsedDpopJwk,
): Boolean {
    if (jws.signatureBytes.size != SIGNATURE_BYTES) return false
    if (parsedJwk.keyAlgorithm == DpopKeyAlgorithm.ES256 && !isValidP256ScalarRange(jws.signatureBytes)) {
        return false
    }
    return try {
        val verifier = Signature.getInstance(parsedJwk.keyAlgorithm.jcaSignatureAlgorithm)
        verifier.initVerify(parsedJwk.publicKey)
        verifier.update(jws.signingInput)
        verifier.verify(jws.signatureBytes)
    } catch (_: GeneralSecurityException) {
        false
    }
}

private fun isValidP256ScalarRange(signatureBytes: ByteArray): Boolean {
    val order = JwkThumbprintCodec.p256Order
    val r = BigInteger(1, signatureBytes.copyOfRange(0, P256_SCALAR_BYTES))
    val s = BigInteger(1, signatureBytes.copyOfRange(P256_SCALAR_BYTES, SIGNATURE_BYTES))
    val isRValid = r >= BigInteger.ONE && r < order
    val isSValid = s >= BigInteger.ONE && s < order
    return isRValid && isSValid
}

private fun verifyPayloadClaims(
    payloadObj: JsonObject,
    context: DpopProofContext,
    actualJkt: String,
    now: Instant,
): AppResult<String, String> {
    val requestError = validateRequestAndClockClaims(payloadObj, context, now)
    if (requestError != null) return AppResult.Error(requestError)
    val jti = payloadObj.stringFieldOrNull("jti")
    val hasValidJtiSize = jti != null && jti.isNotBlank() && jti.length <= MAX_JTI_LENGTH
    if (!hasValidJtiSize || jti.any(Char::isISOControl)) {
        return AppResult.Error("Invalid or missing DPoP jti claim")
    }
    val bindingError = verifyAthAndExpectedJkt(payloadObj, context, actualJkt)
    return if (bindingError != null) AppResult.Error(bindingError) else AppResult.Success(jti)
}

private fun validateRequestAndClockClaims(
    payloadObj: JsonObject,
    context: DpopProofContext,
    now: Instant,
): String? {
    val iatElement = payloadObj["iat"] as? JsonPrimitive
    val iatEpochSeconds = iatElement?.run { if (isString) null else content.toLongOrNull() }
    val allowedIatRange = (now.epochSecond - MAX_CLOCK_SKEW_SECONDS)..(now.epochSecond + MAX_CLOCK_SKEW_SECONDS)
    return when {
        payloadObj.stringFieldOrNull("htm") != context.httpMethod.uppercase(Locale.ROOT) -> "DPoP htm claim mismatch"
        payloadObj.stringFieldOrNull("htu") != context.canonicalHttpUri -> "DPoP htu claim mismatch"
        iatEpochSeconds == null -> "Invalid or missing DPoP iat claim"
        iatEpochSeconds !in allowedIatRange -> "DPoP iat claim outside allowed clock skew"
        else -> null
    }
}

private fun verifyAthAndExpectedJkt(
    payloadObj: JsonObject,
    context: DpopProofContext,
    actualJkt: String,
): String? {
    val presentedToken = context.accessToken
    val athError =
        if (presentedToken == null) {
            if ("ath" in payloadObj) "Unexpected DPoP ath claim when no access token is presented" else null
        } else {
            val actualAth = payloadObj.stringFieldOrNull("ath")
            val expectedAth =
                JwkThumbprintCodec.sha256Base64Url(presentedToken.toByteArray(StandardCharsets.US_ASCII))
            when {
                actualAth == null -> "Missing DPoP ath claim"

                !MessageDigest.isEqual(
                    actualAth.toByteArray(StandardCharsets.US_ASCII),
                    expectedAth.toByteArray(StandardCharsets.US_ASCII),
                ) -> "DPoP ath claim mismatch"

                else -> null
            }
        }
    if (athError != null) return athError

    val expectedJkt = context.expectedJkt ?: return null
    val isJktMatch =
        MessageDigest.isEqual(
            actualJkt.toByteArray(StandardCharsets.US_ASCII),
            expectedJkt.toByteArray(StandardCharsets.US_ASCII),
        )
    return if (isJktMatch) null else "DPoP jkt thumbprint mismatch"
}
