/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.DpopProofContext
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import com.mozgobolt.core.domain.security.DpopValidationResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration

class DpopProofVerifierTest {
    private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val fixedNow = Instant.parse("2026-08-01T12:00:00Z")
    private val p256Order: BigInteger by lazy {
        AlgorithmParameters
            .getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
            .order
    }

    @Test
    fun `accepts valid ES256 and EdDSA proofs without ath on token endpoint`() =
        runBlocking {
            val replayCache = InMemoryDpopReplayCache(nowProvider = { fixedNow })
            val verifier = DpopProofVerifier(replayCache = replayCache, nowProvider = { fixedNow })
            val htu = canonicalizeDpopHtu("HTTPS", "API.MozgoBolt.hu", 443, "/api/v1/auth/login?ignored=1#frag")
            assertEquals("https://api.mozgobolt.hu/api/v1/auth/login", htu)

            val ecKeyPair = generateEcP256KeyPair()
            val ecJwk = ecKeyPair.toP256Jwk()
            val ecExpectedJkt = computeJkt(ecJwk)
            val ecProof =
                signProof(
                    keyPair = ecKeyPair,
                    jcaAlg = "SHA256withECDSAinP1363Format",
                    header = dpopHeader(alg = "ES256", jwk = ecJwk),
                    payload = dpopPayload(htm = "POST", htu = htu, iat = fixedNow.epochSecond),
                )
            val ecResult = verifier.verify(ecProof, DpopProofContext(httpMethod = "post", canonicalHttpUri = htu))
            assertEquals(DpopValidationResult.Valid(ecExpectedJkt), ecResult)

            val edKeyPair = generateEd25519KeyPair()
            val edJwk = edKeyPair.toEd25519Jwk()
            val edExpectedJkt = computeJkt(edJwk)
            val edProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "EdDSA", jwk = edJwk),
                    payload = dpopPayload(htm = "POST", htu = htu, iat = fixedNow.epochSecond),
                )
            val edResult = verifier.verify(edProof, DpopProofContext(httpMethod = "POST", canonicalHttpUri = htu))
            assertEquals(DpopValidationResult.Valid(edExpectedJkt), edResult)
        }

    @Test
    fun `validates ath and expectedJkt on resource requests and forbids ath when no accessToken`() =
        runBlocking<Unit> {
            val replayCache = InMemoryDpopReplayCache(nowProvider = { fixedNow })
            val verifier = DpopProofVerifier(replayCache = replayCache, nowProvider = { fixedNow })
            val htu = canonicalizeDpopHtu("https", "api.mozgobolt.hu", -1, "/api/v1/vehicles")
            val edKeyPair = generateEd25519KeyPair()
            val edJwk = edKeyPair.toEd25519Jwk()
            val jkt = computeJkt(edJwk)
            val presentedBearer = UUID.randomUUID().toString()
            val ath = sha256Base64Url(presentedBearer)

            val validProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "EdDSA", jwk = edJwk),
                    payload = dpopPayload(htm = "GET", htu = htu, iat = fixedNow.epochSecond, ath = ath),
                )
            val validResult =
                verifier.verify(
                    validProof,
                    DpopProofContext(
                        httpMethod = "GET",
                        canonicalHttpUri = htu,
                        accessToken = presentedBearer,
                        expectedJkt = jkt,
                    ),
                )
            assertEquals(DpopValidationResult.Valid(jkt), validResult)

            val mismatchedAthProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "EdDSA", jwk = edJwk),
                    payload =
                        dpopPayload(
                            htm = "GET",
                            htu = htu,
                            iat = fixedNow.epochSecond,
                            ath = sha256Base64Url(UUID.randomUUID().toString()),
                        ),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(
                    mismatchedAthProof,
                    DpopProofContext("GET", htu, accessToken = presentedBearer, expectedJkt = jkt),
                ),
            )

            val missingAthProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "EdDSA", jwk = edJwk),
                    payload = dpopPayload(htm = "GET", htu = htu, iat = fixedNow.epochSecond),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(
                    missingAthProof,
                    DpopProofContext("GET", htu, accessToken = presentedBearer, expectedJkt = jkt),
                ),
            )

            val unexpectedAthProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "EdDSA", jwk = edJwk),
                    payload = dpopPayload(htm = "POST", htu = htu, iat = fixedNow.epochSecond, ath = ath),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(unexpectedAthProof, DpopProofContext("POST", htu, accessToken = null)),
            )

            val wrongJktProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "EdDSA", jwk = edJwk),
                    payload = dpopPayload(htm = "GET", htu = htu, iat = fixedNow.epochSecond, ath = ath),
                )
            val otherJkt = computeJkt(generateEd25519KeyPair().toEd25519Jwk())
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(
                    wrongJktProof,
                    DpopProofContext("GET", htu, accessToken = presentedBearer, expectedJkt = otherJkt),
                ),
            )
        }

    @Test
    fun `rejects alg none, HS256 confusion, alg-key mismatch, wrong typ, and forbidden header parameters`() =
        runBlocking<Unit> {
            val replayCache = InMemoryDpopReplayCache(nowProvider = { fixedNow })
            val verifier = DpopProofVerifier(replayCache = replayCache, nowProvider = { fixedNow })
            val htu = "https://api.mozgobolt.hu/api/v1/auth/refresh"
            val edKeyPair = generateEd25519KeyPair()
            val edJwk = edKeyPair.toEd25519Jwk()
            val ecKeyPair = generateEcP256KeyPair()
            val ecJwk = ecKeyPair.toP256Jwk()

            val payloadB64 = encodeJson(dpopPayload("POST", htu, fixedNow.epochSecond))

            // alg = none
            val algNoneHeader = encodeJson(dpopHeader(alg = "none", jwk = edJwk))
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify("$algNoneHeader.$payloadB64.", DpopProofContext("POST", htu)),
            )

            // alg = HS256 signed with public key bytes (key-confusion)
            val hs256Header = encodeJson(dpopHeader(alg = "HS256", jwk = edJwk))
            val hs256SigningInput = "$hs256Header.$payloadB64".toByteArray(StandardCharsets.US_ASCII)
            val mac =
                Mac.getInstance("HmacSHA256").apply {
                    init(SecretKeySpec(edKeyPair.public.encoded, "HmacSHA256"))
                }
            val hs256Sig = base64UrlEncoder.encodeToString(mac.doFinal(hs256SigningInput))
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify("$hs256Header.$payloadB64.$hs256Sig", DpopProofContext("POST", htu)),
            )

            // alg = ES256 paired with OKP Ed25519 JWK
            val mismatchProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader(alg = "ES256", jwk = edJwk),
                    payload = dpopPayload("POST", htu, fixedNow.epochSecond),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(mismatchProof, DpopProofContext("POST", htu)),
            )

            // wrong typ
            val wrongTypProof =
                signProof(
                    keyPair = ecKeyPair,
                    jcaAlg = "SHA256withECDSAinP1363Format",
                    header = dpopHeader(alg = "ES256", jwk = ecJwk, typ = "JWT"),
                    payload = dpopPayload("POST", htu, fixedNow.epochSecond),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(wrongTypProof, DpopProofContext("POST", htu)),
            )

            // forbidden header parameters: jku, x5u, x5c, crit
            for (forbidden in listOf("jku", "x5u", "x5c", "crit")) {
                val evilHeader =
                    buildJsonObject {
                        put("typ", "dpop+jwt")
                        put("alg", "EdDSA")
                        put("jwk", edJwk)
                        put(forbidden, "https://attacker.example/jwks.json")
                    }
                val evilProof =
                    signProof(
                        keyPair = edKeyPair,
                        jcaAlg = "Ed25519",
                        header = evilHeader,
                        payload = dpopPayload("POST", htu, fixedNow.epochSecond),
                    )
                assertIs<DpopValidationResult.Invalid>(
                    verifier.verify(evilProof, DpopProofContext("POST", htu)),
                    "Must reject forbidden JOSE header '$forbidden'",
                )
            }

            // control-char kid abuse is rejected, while benign kid is ignored in favor of embedded jwk
            val controlKidHeader =
                buildJsonObject {
                    put("typ", "dpop+jwt")
                    put("alg", "EdDSA")
                    put("jwk", edJwk)
                    put("kid", "bad\u0000kid")
                }
            val controlKidProof =
                signProof(
                    keyPair = edKeyPair,
                    jcaAlg = "Ed25519",
                    header = controlKidHeader,
                    payload = dpopPayload("POST", htu, fixedNow.epochSecond),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(controlKidProof, DpopProofContext("POST", htu)),
            )
        }

    @Test
    fun `rejects invalid ES256 scalar bounds zero or at least curve order`() =
        runBlocking {
            val replayCache = InMemoryDpopReplayCache(nowProvider = { fixedNow })
            val verifier = DpopProofVerifier(replayCache = replayCache, nowProvider = { fixedNow })
            val htu = "https://api.mozgobolt.hu/api/v1/auth/login"
            val ecKeyPair = generateEcP256KeyPair()
            val ecJwk = ecKeyPair.toP256Jwk()
            val headerB64 = encodeJson(dpopHeader("ES256", ecJwk))
            val payloadB64 = encodeJson(dpopPayload("POST", htu, fixedNow.epochSecond))

            val zero = BigInteger.ZERO.toUnsigned32Bytes()
            val one = BigInteger.ONE.toUnsigned32Bytes()
            val orderBytes = p256Order.toUnsigned32Bytes()
            val badSignatures =
                listOf(
                    zero + one,
                    one + zero,
                    orderBytes + one,
                    one + orderBytes,
                    ByteArray(63) { 1 },
                )
            for (badSig in badSignatures) {
                val proof = "$headerB64.$payloadB64.${base64UrlEncoder.encodeToString(badSig)}"
                assertIs<DpopValidationResult.Invalid>(
                    verifier.verify(proof, DpopProofContext("POST", htu)),
                )
            }
        }

    @Test
    fun `rejects htm mismatch, htu mismatch, skewed or non-integer iat, and invalid jti`() =
        runBlocking {
            val replayCache = InMemoryDpopReplayCache(nowProvider = { fixedNow })
            val verifier = DpopProofVerifier(replayCache = replayCache, nowProvider = { fixedNow })
            val htu = "https://api.mozgobolt.hu/api/v1/auth/login"
            val edKeyPair = generateEd25519KeyPair()
            val edJwk = edKeyPair.toEd25519Jwk()

            // htm mismatch
            val wrongHtm =
                signProof(
                    edKeyPair,
                    "Ed25519",
                    dpopHeader("EdDSA", edJwk),
                    dpopPayload("GET", htu, fixedNow.epochSecond),
                )
            assertIs<DpopValidationResult.Invalid>(verifier.verify(wrongHtm, DpopProofContext("POST", htu)))

            // htu mismatch
            val wrongHtu =
                signProof(
                    edKeyPair,
                    "Ed25519",
                    dpopHeader("EdDSA", edJwk),
                    dpopPayload("POST", "https://api.mozgobolt.hu/api/v1/other", fixedNow.epochSecond),
                )
            assertIs<DpopValidationResult.Invalid>(verifier.verify(wrongHtu, DpopProofContext("POST", htu)))

            // expired (-61s) and future (+61s) iat rejected
            for (badDelta in listOf(-61L, 61L)) {
                val skewedProof =
                    signProof(
                        edKeyPair,
                        "Ed25519",
                        dpopHeader("EdDSA", edJwk),
                        dpopPayload("POST", htu, fixedNow.epochSecond + badDelta),
                    )
                assertIs<DpopValidationResult.Invalid>(
                    verifier.verify(skewedProof, DpopProofContext("POST", htu)),
                )
            }

            // boundary (+-60s) iat accepted
            for (boundaryDelta in listOf(-60L, 60L)) {
                val boundaryProof =
                    signProof(
                        edKeyPair,
                        "Ed25519",
                        dpopHeader("EdDSA", edJwk),
                        dpopPayload("POST", htu, fixedNow.epochSecond + boundaryDelta),
                    )
                assertIs<DpopValidationResult.Valid>(
                    verifier.verify(boundaryProof, DpopProofContext("POST", htu)),
                )
            }

            // string or float iat rejected
            val stringIatPayload =
                buildJsonObject {
                    put("htm", "POST")
                    put("htu", htu)
                    put("iat", fixedNow.epochSecond.toString())
                    put("jti", UUID.randomUUID().toString())
                }
            val floatIatPayload =
                buildJsonObject {
                    put("htm", "POST")
                    put("htu", htu)
                    put("iat", fixedNow.epochSecond.toDouble() + 0.5)
                    put("jti", UUID.randomUUID().toString())
                }
            for (badPayload in listOf(stringIatPayload, floatIatPayload)) {
                val proof = signProof(edKeyPair, "Ed25519", dpopHeader("EdDSA", edJwk), badPayload)
                assertIs<DpopValidationResult.Invalid>(verifier.verify(proof, DpopProofContext("POST", htu)))
            }

            // invalid jti: empty, >128 chars, control character
            for (badJti in listOf("", " ", "a".repeat(129), "jti\nnewline")) {
                val proof =
                    signProof(
                        edKeyPair,
                        "Ed25519",
                        dpopHeader("EdDSA", edJwk),
                        dpopPayload("POST", htu, fixedNow.epochSecond, jti = badJti),
                    )
                assertIs<DpopValidationResult.Invalid>(verifier.verify(proof, DpopProofContext("POST", htu)))
            }
        }

    @Test
    fun `forged proof does not pollute replay cache and valid replay is rejected`() =
        runBlocking<Unit> {
            val backingCache = InMemoryDpopReplayCache(nowProvider = { fixedNow })
            var cacheCallCount = 0
            var recordedTtl: Duration? = null
            val spyCache =
                DpopReplayCache { jkt, jti, ttl ->
                    cacheCallCount++
                    recordedTtl = ttl
                    backingCache.markIfFresh(jkt, jti, ttl)
                }
            val verifier = DpopProofVerifier(replayCache = spyCache, nowProvider = { fixedNow })
            val htu = "https://api.mozgobolt.hu/api/v1/auth/login"
            val victimKeyPair = generateEd25519KeyPair()
            val victimJwk = victimKeyPair.toEd25519Jwk()
            val victimJkt = computeJkt(victimJwk)
            val sharedJti = UUID.randomUUID().toString()

            // Forged signature using attacker key with victim's JWK and jti
            val attackerKeyPair = generateEd25519KeyPair()
            val forgedProof =
                signProof(
                    keyPair = attackerKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader("EdDSA", victimJwk),
                    payload = dpopPayload("POST", htu, fixedNow.epochSecond, jti = sharedJti),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(forgedProof, DpopProofContext("POST", htu)),
            )
            assertEquals(0, cacheCallCount, "Forged proof must never touch the replay cache")

            // Valid signature with wrong htm also must not pollute replay cache
            val wrongClaimProof =
                signProof(
                    keyPair = victimKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader("EdDSA", victimJwk),
                    payload = dpopPayload("GET", htu, fixedNow.epochSecond, jti = sharedJti),
                )
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(wrongClaimProof, DpopProofContext("POST", htu)),
            )
            assertEquals(0, cacheCallCount, "Claim-mismatched proof must never touch the replay cache")

            // Victim's legitimate proof with same jti still succeeds once
            val legitimateProof =
                signProof(
                    keyPair = victimKeyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader("EdDSA", victimJwk),
                    payload = dpopPayload("POST", htu, fixedNow.epochSecond, jti = sharedJti),
                )
            assertEquals(
                DpopValidationResult.Valid(victimJkt),
                verifier.verify(legitimateProof, DpopProofContext("POST", htu)),
            )
            assertEquals(1, cacheCallCount)
            assertEquals(180L, recordedTtl?.inWholeSeconds)

            // Replaying the same legitimate proof fails
            assertIs<DpopValidationResult.Invalid>(
                verifier.verify(legitimateProof, DpopProofContext("POST", htu)),
            )
        }

    @Test
    fun `maps ReplayStoreUnavailable when replay cache fails closed`() =
        runBlocking {
            val unavailableCache = DpopReplayCache { _, _, _ -> DpopReplayResult.StoreUnavailable }
            val verifier = DpopProofVerifier(replayCache = unavailableCache, nowProvider = { fixedNow })
            val htu = "https://api.mozgobolt.hu/api/v1/auth/login"
            val keyPair = generateEd25519KeyPair()
            val proof =
                signProof(
                    keyPair = keyPair,
                    jcaAlg = "Ed25519",
                    header = dpopHeader("EdDSA", keyPair.toEd25519Jwk()),
                    payload = dpopPayload("POST", htu, fixedNow.epochSecond),
                )

            assertEquals(
                DpopValidationResult.ReplayStoreUnavailable,
                verifier.verify(proof, DpopProofContext("POST", htu)),
            )
        }

    @Test
    fun `canonicalizeDpopHtu handles ports, queries, fragments, empty paths, and IPv6`() {
        assertEquals(
            "http://example.com/token",
            canonicalizeDpopHtu("HTTP", "Example.COM", 80, "/token?a=1#b"),
        )
        assertEquals(
            "https://example.com:8443/token",
            canonicalizeDpopHtu("HTTPS", "example.com", 8443, "/token?a=1"),
        )
        assertEquals(
            "http://example.com:8080/",
            canonicalizeDpopHtu("http", "example.com", 8080, "?q=1#frag"),
        )
        assertEquals(
            "https://[::1]/v1/items",
            canonicalizeDpopHtu("https", "::1", 443, "v1/items"),
        )
    }

    private fun generateEd25519KeyPair(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun generateEcP256KeyPair(): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()

    private fun KeyPair.toEd25519Jwk(): JsonObject {
        val rawPublic = public.encoded.copyOfRange(12, 44)
        return buildJsonObject {
            put("kty", "OKP")
            put("crv", "Ed25519")
            put("x", base64UrlEncoder.encodeToString(rawPublic))
        }
    }

    private fun KeyPair.toP256Jwk(): JsonObject {
        val ecPub = (public ?: error("missing public key")) as ECPublicKey
        return buildJsonObject {
            put("kty", "EC")
            put("crv", "P-256")
            put("x", base64UrlEncoder.encodeToString(ecPub.w.affineX.toUnsigned32Bytes()))
            put("y", base64UrlEncoder.encodeToString(ecPub.w.affineY.toUnsigned32Bytes()))
        }
    }

    private fun computeJkt(jwk: JsonObject): String =
        (JwkThumbprintCodec.computeThumbprint(jwk) as AppResult.Success).data

    private fun dpopHeader(
        alg: String,
        jwk: JsonObject,
        typ: String = "dpop+jwt",
    ): JsonObject =
        buildJsonObject {
            put("typ", typ)
            put("alg", alg)
            put("jwk", jwk)
        }

    private fun dpopPayload(
        htm: String,
        htu: String,
        iat: Long,
        jti: String = UUID.randomUUID().toString(),
        ath: String? = null,
    ): JsonObject =
        buildJsonObject {
            put("htm", htm)
            put("htu", htu)
            put("iat", iat)
            put("jti", jti)
            if (ath != null) put("ath", JsonPrimitive(ath))
        }

    private fun signProof(
        keyPair: KeyPair,
        jcaAlg: String,
        header: JsonObject,
        payload: JsonObject,
    ): String {
        val headerB64 = encodeJson(header)
        val payloadB64 = encodeJson(payload)
        val signingInput = "$headerB64.$payloadB64"
        val signer = Signature.getInstance(jcaAlg)
        signer.initSign(keyPair.private)
        signer.update(signingInput.toByteArray(StandardCharsets.US_ASCII))
        val sigB64 = base64UrlEncoder.encodeToString(signer.sign())
        return "$signingInput.$sigB64"
    }

    private fun encodeJson(obj: JsonObject): String =
        base64UrlEncoder.encodeToString(obj.toString().toByteArray(StandardCharsets.UTF_8))

    private fun sha256Base64Url(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.US_ASCII))
        return base64UrlEncoder.encodeToString(digest)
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
