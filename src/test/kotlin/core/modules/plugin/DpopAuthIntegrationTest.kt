/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTCreator
import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.Ed25519JwtAlgorithm
import com.mozgobolt.core.data.security.Ed25519KeyCodec
import com.mozgobolt.core.data.security.JwkThumbprintCodec
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.routing.dto.response.PROBLEM_JSON_CONTENT_TYPE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenSessionValidator
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.optionalAuthRateLimitedApi
import com.mozgobolt.core.utility.functions.protectedApi
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class DpopAuthIntegrationTest {
    private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()

    @Test
    fun `bound access token succeeds with Authorization DPoP and valid EdDSA and ES256 proofs`() =
        testApplication {
            configureTestEnvironment()
            val tokenManager = newTokenManager()
            application {
                installTestModules(tokenManager = tokenManager)
                installDpopProtectedRoute()
            }

            val edKeyPair = generateEd25519KeyPair()
            val edJwk = edKeyPair.toEd25519Jwk()
            val edJkt = computeJkt(edJwk)
            val edToken = tokenManager.generateAccessToken(1L, "BUYER", "fam-ed", Instant.now(), edJkt)
            val edProof =
                signDpopProof(
                    keyPair = edKeyPair,
                    alg = "EdDSA",
                    jcaAlg = "Ed25519",
                    jwk = edJwk,
                    htm = "GET",
                    htu = "http://localhost/protected",
                    accessToken = edToken,
                )

            val edResponse =
                client.get("/protected?ignored=1") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $edToken")
                    header(AuthConstants.HEADER_DPOP, edProof)
                }
            assertEquals(HttpStatusCode.OK, edResponse.status)
            assertEquals("user:1", edResponse.bodyAsText())

            val ecKeyPair = generateEcP256KeyPair()
            val ecJwk = ecKeyPair.toP256Jwk()
            val ecJkt = computeJkt(ecJwk)
            val ecToken = tokenManager.generateAccessToken(2L, "VENDOR", "fam-ec", Instant.now(), ecJkt)
            val ecProof =
                signDpopProof(
                    keyPair = ecKeyPair,
                    alg = "ES256",
                    jcaAlg = "SHA256withECDSAinP1363Format",
                    jwk = ecJwk,
                    htm = "GET",
                    htu = "http://localhost/protected",
                    accessToken = ecToken,
                )

            val ecResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $ecToken")
                    header(AuthConstants.HEADER_DPOP, ecProof)
                }
            assertEquals(HttpStatusCode.OK, ecResponse.status)
            assertEquals("user:2", ecResponse.bodyAsText())
        }

    @Test
    fun `bound token rejects Bearer downgrade, missing or duplicate header, bad claims, wrong key, and replay`() =
        testApplication {
            configureTestEnvironment()
            val tokenManager = newTokenManager()
            application {
                installTestModules(tokenManager = tokenManager)
                installDpopProtectedRoute()
            }

            val clientKeyPair = generateEd25519KeyPair()
            val clientJwk = clientKeyPair.toEd25519Jwk()
            val clientJkt = computeJkt(clientJwk)
            val boundToken = tokenManager.generateAccessToken(10L, "BUYER", "fam-10", Instant.now(), clientJkt)
            val htu = "http://localhost/protected"

            // 1. Bearer downgrade attack
            val bearerDowngrade = client.get("/protected") { bearerAuth(boundToken) }
            assertInvalidDpopProof(bearerDowngrade)

            // 2. Missing DPoP header
            val missingProof =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                }
            assertInvalidDpopProof(missingProof)

            // 3. Duplicate DPoP headers
            val validProofOnce =
                signDpopProof(clientKeyPair, "EdDSA", "Ed25519", clientJwk, "GET", htu, boundToken)
            val validProofTwice =
                signDpopProof(clientKeyPair, "EdDSA", "Ed25519", clientJwk, "GET", htu, boundToken)
            val duplicateHeaders =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, validProofOnce)
                    header(AuthConstants.HEADER_DPOP, validProofTwice)
                }
            assertInvalidDpopProof(duplicateHeaders)

            // 4. Tampered ath
            val tamperedAthProof =
                signDpopProof(
                    keyPair = clientKeyPair,
                    alg = "EdDSA",
                    jcaAlg = "Ed25519",
                    jwk = clientJwk,
                    htm = "GET",
                    htu = htu,
                    accessToken = UUID.randomUUID().toString(),
                )
            val tamperedAthResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, tamperedAthProof)
                }
            assertInvalidDpopProof(tamperedAthResponse)

            // 5. Wrong htm
            val wrongHtmProof =
                signDpopProof(clientKeyPair, "EdDSA", "Ed25519", clientJwk, "POST", htu, boundToken)
            val wrongHtmResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, wrongHtmProof)
                }
            assertInvalidDpopProof(wrongHtmResponse)

            // 6. Wrong htu
            val wrongHtuProof =
                signDpopProof(
                    clientKeyPair,
                    "EdDSA",
                    "Ed25519",
                    clientJwk,
                    "GET",
                    "http://localhost/other",
                    boundToken,
                )
            val wrongHtuResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, wrongHtuProof)
                }
            assertInvalidDpopProof(wrongHtuResponse)

            // 7. Wrong keypair (jkt mismatch)
            val attackerKeyPair = generateEd25519KeyPair()
            val attackerProof =
                signDpopProof(
                    attackerKeyPair,
                    "EdDSA",
                    "Ed25519",
                    attackerKeyPair.toEd25519Jwk(),
                    "GET",
                    htu,
                    boundToken,
                )
            val wrongKeyResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, attackerProof)
                }
            assertInvalidDpopProof(wrongKeyResponse)

            // 8. Replayed jti (first accepted, second rejected)
            val freshProof =
                signDpopProof(clientKeyPair, "EdDSA", "Ed25519", clientJwk, "GET", htu, boundToken)
            val firstUse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, freshProof)
                }
            val replayedUse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, freshProof)
                }
            assertEquals(HttpStatusCode.OK, firstUse.status)
            assertInvalidDpopProof(replayedUse)
        }

    @Test
    fun `unbound token works with Bearer by default and rejects DPoP scheme confusion`() =
        testApplication {
            configureTestEnvironment()
            val tokenManager = newTokenManager()
            application {
                installTestModules(tokenManager = tokenManager)
                installDpopProtectedRoute()
            }

            val unboundToken = tokenManager.generateAccessToken(5L, "BUYER", "fam-5", Instant.now(), null)
            val bearerResponse = client.get("/protected") { bearerAuth(unboundToken) }
            assertEquals(HttpStatusCode.OK, bearerResponse.status)
            assertEquals("user:5", bearerResponse.bodyAsText())

            val keyPair = generateEd25519KeyPair()
            val proof =
                signDpopProof(
                    keyPair = keyPair,
                    alg = "EdDSA",
                    jcaAlg = "Ed25519",
                    jwk = keyPair.toEd25519Jwk(),
                    htm = "GET",
                    htu = "http://localhost/protected",
                    accessToken = unboundToken,
                )
            val schemeConfusionResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $unboundToken")
                    header(AuthConstants.HEADER_DPOP, proof)
                }
            assertInvalidDpopProof(schemeConfusionResponse)
        }

    @Test
    fun `unbound Bearer token is rejected when isDpopRequired is true while bound DPoP succeeds`() =
        testApplication {
            configureTestEnvironment()
            val tokenManager = newTokenManager()
            application {
                installTestModules(tokenManager = tokenManager)
                dependencies {
                    provide<AppConfig> { testAppConfig(isDpopRequired = true) }
                }
                installDpopProtectedRoute()
            }

            val unboundToken = tokenManager.generateAccessToken(7L, "BUYER", "fam-7", Instant.now(), null)
            val rejectedBearer = client.get("/protected") { bearerAuth(unboundToken) }
            assertInvalidDpopProof(rejectedBearer)

            val keyPair = generateEd25519KeyPair()
            val jwk = keyPair.toEd25519Jwk()
            val boundToken =
                tokenManager.generateAccessToken(7L, "BUYER", "fam-7", Instant.now(), computeJkt(jwk))
            val proof =
                signDpopProof(
                    keyPair = keyPair,
                    alg = "EdDSA",
                    jcaAlg = "Ed25519",
                    jwk = jwk,
                    htm = "GET",
                    htu = "http://localhost/protected",
                    accessToken = boundToken,
                )
            val acceptedDpop =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, proof)
                }
            assertEquals(HttpStatusCode.OK, acceptedDpop.status)
            assertEquals("user:7", acceptedDpop.bodyAsText())
        }

    @Test
    fun `replay store unavailability returns 503 DPOP_REPLAY_STORE_UNAVAILABLE with Retry-After 5`() =
        testApplication {
            configureTestEnvironment()
            val tokenManager = newTokenManager()
            application {
                installTestModules(tokenManager = tokenManager)
                dependencies {
                    provide<DpopVerifier> {
                        DpopProofVerifier(
                            replayCache = DpopReplayCache { _, _, _ -> DpopReplayResult.StoreUnavailable },
                        )
                    }
                }
                installDpopProtectedRoute()
            }

            val keyPair = generateEd25519KeyPair()
            val jwk = keyPair.toEd25519Jwk()
            val boundToken =
                tokenManager.generateAccessToken(9L, "VENDOR", "fam-9", Instant.now(), computeJkt(jwk))
            val proof =
                signDpopProof(
                    keyPair = keyPair,
                    alg = "EdDSA",
                    jcaAlg = "Ed25519",
                    jwk = jwk,
                    htm = "GET",
                    htu = "http://localhost/protected",
                    accessToken = boundToken,
                )

            val response =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, proof)
                }

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals("5", response.headers[HttpHeaders.RetryAfter])
            assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
            assertEquals("DPOP_REPLAY_STORE_UNAVAILABLE", response.decodeProblem().code)
        }

    @Test
    fun `malformed cnf claims fail closed with 401`() =
        testApplication {
            configureTestEnvironment()
            val signingKeyPair = Ed25519KeyCodec.generateKeyPair()
            val tokenManager =
                JwtTokenManager(
                    activeKeyId = "v1",
                    signingPrivateKey = signingKeyPair.private,
                    verificationKeys = mapOf("v1" to signingKeyPair.public),
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    tokenHashKey = UUID.randomUUID().toString(),
                )
            application {
                installTestModules(tokenManager = tokenManager)
                installDpopProtectedRoute()
            }

            val clientKeyPair = generateEd25519KeyPair()
            val clientJwk = clientKeyPair.toEd25519Jwk()
            val clientJkt = computeJkt(clientJwk)
            val malformedTokens =
                listOf(
                    craftTokenWithCnf(signingKeyPair) { withClaim(AuthConstants.CLAIM_CNF, "not-an-object") },
                    craftTokenWithCnf(signingKeyPair) {
                        withClaim(AuthConstants.CLAIM_CNF, emptyMap<String, String>())
                    },
                    craftTokenWithCnf(signingKeyPair) {
                        withClaim(
                            AuthConstants.CLAIM_CNF,
                            mapOf(AuthConstants.CLAIM_JKT to clientJkt, "extra" to "unexpected"),
                        )
                    },
                    craftTokenWithCnf(signingKeyPair) {
                        withClaim(AuthConstants.CLAIM_CNF, mapOf(AuthConstants.CLAIM_JKT to "   "))
                    },
                    craftTokenWithCnf(signingKeyPair) {
                        withClaim(AuthConstants.CLAIM_CNF, mapOf(AuthConstants.CLAIM_JKT to 123))
                    },
                )

            malformedTokens.forEach { token ->
                val proof =
                    signDpopProof(
                        keyPair = clientKeyPair,
                        alg = "EdDSA",
                        jcaAlg = "Ed25519",
                        jwk = clientJwk,
                        htm = "GET",
                        htu = "http://localhost/protected",
                        accessToken = token,
                    )
                val dpopResponse =
                    client.get("/protected") {
                        header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $token")
                        header(AuthConstants.HEADER_DPOP, proof)
                    }
                val bearerResponse = client.get("/protected") { bearerAuth(token) }

                assertEquals(HttpStatusCode.Unauthorized, dpopResponse.status)
                assertEquals(HttpStatusCode.Unauthorized, bearerResponse.status)
            }
        }

    @Test
    fun `optionalAuthRateLimitedApi degrades failed DPoP and revoked session keeps Bearer challenge`() =
        testApplication {
            configureTestEnvironment()
            val tokenManager = newTokenManager()
            var isSessionActive = true
            val defaultValidator = testAccessTokenSessionValidator()
            application {
                installTestModules(
                    tokenManager = tokenManager,
                    accessTokenSessionValidator =
                        AccessTokenSessionValidator { userId, familyId, expiresAt ->
                            if (isSessionActive) {
                                defaultValidator.remainingValidity(userId, familyId, expiresAt)
                            } else {
                                null
                            }
                        },
                )
                installDpopProtectedRoute()
                routing {
                    optionalAuthRateLimitedApi {
                        get("/optional") {
                            val userId = call.currentUserIdOrNull()
                            call.respondText(userId?.toString() ?: "anon")
                        }
                    }
                }
            }

            val keyPair = generateEd25519KeyPair()
            val jwk = keyPair.toEd25519Jwk()
            val boundToken =
                tokenManager.generateAccessToken(11L, "BUYER", "fam-11", Instant.now(), computeJkt(jwk))

            // Optional route with invalid DPoP scheme/missing proof degrades to anonymous
            val optionalResponse = client.get("/optional") { bearerAuth(boundToken) }
            assertEquals(HttpStatusCode.OK, optionalResponse.status)
            assertEquals("anon", optionalResponse.bodyAsText())

            // Revoked session with valid bound token + valid DPoP proof returns UNAUTHORIZED (not INVALID_DPOP_PROOF)
            isSessionActive = false
            val validProof =
                signDpopProof(
                    keyPair = keyPair,
                    alg = "EdDSA",
                    jcaAlg = "Ed25519",
                    jwk = jwk,
                    htm = "GET",
                    htu = "http://localhost/protected",
                    accessToken = boundToken,
                )
            val revokedResponse =
                client.get("/protected") {
                    header(HttpHeaders.Authorization, "${AuthConstants.SCHEME_DPOP} $boundToken")
                    header(AuthConstants.HEADER_DPOP, validProof)
                }
            assertEquals(HttpStatusCode.Unauthorized, revokedResponse.status)
            assertEquals("UNAUTHORIZED", revokedResponse.decodeProblem().code)
            assertContains(
                revokedResponse.headers[HttpHeaders.WWWAuthenticate].orEmpty(),
                """Bearer realm="MozgoBolt", error="invalid_token"""",
            )
        }

    private fun Application.installDpopProtectedRoute() {
        routing {
            protectedApi {
                get("/protected") {
                    call.respondText("user:${call.currentUserIdOrNull()}")
                }
            }
        }
    }

    private suspend fun assertInvalidDpopProof(response: HttpResponse) {
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
        assertEquals("INVALID_DPOP_PROOF", response.decodeProblem().code)
        val wwwAuth = response.headers[HttpHeaders.WWWAuthenticate].orEmpty()
        assertContains(wwwAuth, """DPoP realm="MozgoBolt"""")
        assertContains(wwwAuth, """error="invalid_dpop_proof"""")
        assertContains(wwwAuth, """algs="ES256 EdDSA"""")
    }

    private suspend fun HttpResponse.decodeProblem(): ProblemDetails = Json.decodeFromString(bodyAsText())

    private fun newTokenManager(): JwtTokenManager =
        JwtTokenManager(
            secret = UUID.randomUUID().toString(),
            audience = TEST_JWT_AUDIENCE,
            issuer = TEST_JWT_ISSUER,
            tokenHashKey = UUID.randomUUID().toString(),
        )

    private fun testAppConfig(isDpopRequired: Boolean): AppConfig =
        AppConfig(
            database =
                AppConfig.Database(
                    url = "jdbc:postgresql://localhost:5432/test",
                    user = "test",
                    password = UUID.randomUUID().toString(),
                ),
            jwt =
                AppConfig.Jwt(
                    secret = UUID.randomUUID().toString(),
                    issuer = TEST_JWT_ISSUER,
                    audience = TEST_JWT_AUDIENCE,
                ),
            security =
                AppConfig.Security(
                    passwordPepper = UUID.randomUUID().toString(),
                    isDpopRequired = isDpopRequired,
                ),
            cors = AppConfig.Cors(),
            email = AppConfig.Email(),
        )

    private fun craftTokenWithCnf(
        signingKeyPair: KeyPair,
        configureCnf: JWTCreator.Builder.() -> Unit,
    ): String {
        val now = Instant.now()
        return JWT
            .create()
            .withHeader(mapOf("typ" to JwtTokenManager.ACCESS_TOKEN_JOSE_TYP))
            .withKeyId("v1")
            .withAudience(TEST_JWT_AUDIENCE)
            .withIssuer(TEST_JWT_ISSUER)
            .withJWTId(UUID.randomUUID().toString())
            .withIssuedAt(now)
            .withNotBefore(now)
            .withExpiresAt(now.plusSeconds(300))
            .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
            .withClaim(AuthConstants.CLAIM_USER_ROLE, "BUYER")
            .withClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID, UUID.randomUUID().toString())
            .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_ACCESS)
            .apply(configureCnf)
            .sign(
                Ed25519JwtAlgorithm(
                    signingPrivateKey = signingKeyPair.private,
                    verificationKeys = mapOf("v1" to signingKeyPair.public),
                    expectedJoseType = JwtTokenManager.ACCESS_TOKEN_JOSE_TYP,
                ),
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

    private fun signDpopProof(
        keyPair: KeyPair,
        alg: String,
        jcaAlg: String,
        jwk: JsonObject,
        htm: String,
        htu: String,
        accessToken: String,
    ): String {
        val header =
            buildJsonObject {
                put("typ", "dpop+jwt")
                put("alg", alg)
                put("jwk", jwk)
            }
        val payload =
            buildJsonObject {
                put("htm", htm)
                put("htu", htu)
                put("iat", Instant.now().epochSecond)
                put("jti", UUID.randomUUID().toString())
                put("ath", sha256Base64Url(accessToken))
            }
        val headerB64 = base64UrlEncoder.encodeToString(header.toString().toByteArray(StandardCharsets.UTF_8))
        val payloadB64 = base64UrlEncoder.encodeToString(payload.toString().toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$headerB64.$payloadB64"
        val signer = Signature.getInstance(jcaAlg)
        signer.initSign(keyPair.private)
        signer.update(signingInput.toByteArray(StandardCharsets.US_ASCII))
        val sigB64 = base64UrlEncoder.encodeToString(signer.sign())
        return "$signingInput.$sigB64"
    }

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
