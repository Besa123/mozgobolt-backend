/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.security

import com.auth0.jwt.exceptions.JWTVerificationException
import com.mozgobolt.core.data.security.AesGcmPaginationCursorCodec
import com.mozgobolt.core.data.security.Ed25519KeyCodec
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.routing.parseIfMatchVersion
import com.mozgobolt.feature.vehicle.domain.model.PictureUrl
import java.util.Base64
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

class ParserFuzzTest {
    private val fuzzInputs: List<String> by lazy { buildAdversarialInputs(Random(FUZZ_SEED)) }

    @Test
    fun `PictureUrl parseExternal, parseForVehicle, and validateSyntaxIssues are total on 500+ fuzz inputs`() {
        val allowedHosts = setOf("cdn.example.com", "xn--bcher-kva.example")
        for ((index, input) in fuzzInputs.withIndex()) {
            assertTotal("PictureUrl.parseExternal[$index]") {
                PictureUrl.parseExternal(input, allowedHosts)
            }
            assertTotal("PictureUrl.parseForVehicle[$index]") {
                PictureUrl.parseForVehicle(input, vehicleId = 42L, allowedHosts = allowedHosts)
            }
            assertTotal("PictureUrl.validateSyntaxIssues(false)[$index]") {
                PictureUrl.validateSyntaxIssues(input, allowSelfRoute = false)
            }
            assertTotal("PictureUrl.validateSyntaxIssues(true)[$index]") {
                PictureUrl.validateSyntaxIssues(input, allowSelfRoute = true)
            }
        }
    }

    @Test
    fun `PaginationCursorCodec decode is total and rejects arbitrary fuzz inputs`() {
        val codec = AesGcmPaginationCursorCodec(masterSecret = "${UUID.randomUUID()}-${UUID.randomUUID()}")
        val context =
            PaginationCursorContext(
                endpoint = "GET /api/v1/companies",
                principalId = 1L,
                scopeKey = "scope",
                sortSpec = "id:asc",
            )
        for ((index, input) in fuzzInputs.withIndex()) {
            val result =
                assertTotal("PaginationCursorCodec.decode[$index]") {
                    codec.decode(input, context)
                }
            assertTrue(result is AppResult.Error, "fuzz input [$index] unexpectedly decoded as Success")
        }
    }

    @Test
    fun `StandardEmailValidator isValid is total on 500+ adversarial inputs`() {
        val validator = StandardEmailValidator()
        for ((index, input) in fuzzInputs.withIndex()) {
            assertTotal("StandardEmailValidator.isValid[$index]") {
                validator.isValid(input)
            }
        }
    }

    @Test
    fun `JwtTokenManager verify methods never crash with unhandled parser exceptions on fuzz inputs`() {
        val keyPair = Ed25519KeyCodec.generateKeyPair()
        val manager =
            JwtTokenManager(
                activeKeyId = "v1",
                signingPrivateKey = keyPair.private,
                verificationKeys = mapOf("v1" to keyPair.public),
                audience = "fuzz-aud",
                issuer = "fuzz-iss",
                tokenHashKey = UUID.randomUUID().toString(),
            )
        for ((index, input) in fuzzInputs.withIndex()) {
            val refreshUserId =
                assertTotal("JwtTokenManager.verifyAndGetUserIdFromRefreshToken[$index]") {
                    manager.verifyAndGetUserIdFromRefreshToken(input)
                }
            assertTrue(refreshUserId == null, "fuzz input [$index] unexpectedly verified as refresh token")

            assertOnlyJwtVerificationException("JwtTokenManager.accessTokenVerifier.verify[$index]") {
                manager.accessTokenVerifier.verify(input)
            }
        }
    }

    @Test
    fun `parseIfMatchVersion is total on 500+ adversarial ETag inputs`() {
        for ((index, input) in fuzzInputs.withIndex()) {
            assertTotal("parseIfMatchVersion(single)[$index]") {
                parseIfMatchVersion(listOf(input))
            }
            assertTotal("parseIfMatchVersion(multi)[$index]") {
                parseIfMatchVersion(listOf(input, "\"v1\""))
            }
        }
    }

    private fun <T> assertTotal(
        label: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (ex: Exception) {
            fail("$label threw unhandled ${ex::class.qualifiedName ?: "unknown"}: ${ex.message ?: "<no message>"}")
        }

    private fun assertOnlyJwtVerificationException(
        label: String,
        block: () -> Unit,
    ) {
        try {
            block()
            fail("$label unexpectedly accepted fuzz input")
        } catch (_: JWTVerificationException) {
            // Expected verification rejection.
        } catch (ex: Exception) {
            fail("$label threw unexpected ${ex::class.qualifiedName ?: "unknown"}: ${ex.message ?: "<no message>"}")
        }
    }

    private fun buildAdversarialInputs(rng: Random): List<String> {
        val fixed =
            listOf(
                "",
                "   ",
                "\u0000",
                "a\u0000b",
                "\uD800",
                "\uDFFF",
                "\uD83D\uDE00",
                "\u202Eevil\u200B",
                "https://xn--bcher-kva.example/a.jpg",
                "https://xn--invalid-punycode-99999999999999999999999999.com/a.jpg",
                "https://user:pass@127.0.0.1/a.jpg",
                "https://cdn.example.com\\@evil.example/a.jpg",
                "https://cdn.example.com/%00%2e%2e/a.jpg",
                "\"v99999999999999999999999999999999999\"",
                "\"v0\"",
                "\"v-1\"",
                "W/\"v1\"",
                "a".repeat(HUGE_INPUT_LENGTH),
                "https://cdn.example.com/" + "p".repeat(HUGE_INPUT_LENGTH),
                "a.".repeat(500) + "@example.com",
                "eyJhbGciOiJFZERTQSJ9.eyJ1c2VySWQiOjF9.",
                "..",
                "...",
                ":::",
            )
        val generated = List(RANDOM_INPUT_COUNT) { index -> generateRandomVector(rng, index) }
        return fixed + generated
    }

    private fun generateRandomVector(
        rng: Random,
        index: Int,
    ): String =
        when (index % 5) {
            0 -> {
                randomMixedChars(rng, rng.nextInt(1, 256))
            }

            1 -> {
                "https://" + randomMixedChars(rng, rng.nextInt(1, 180))
            }

            2 -> {
                randomMixedChars(rng, rng.nextInt(1, 64)) + "@" + randomMixedChars(rng, rng.nextInt(1, 64))
            }

            3 -> {
                val rawBytes = rng.nextBytes(rng.nextInt(1, 128))
                if (index % 2 == 0) {
                    Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
                } else {
                    rawBytes.decodeToString()
                }
            }

            else -> {
                listOf(
                    randomMixedChars(rng, rng.nextInt(0, 48)),
                    randomMixedChars(rng, rng.nextInt(0, 48)),
                    randomMixedChars(rng, rng.nextInt(0, 48)),
                ).joinToString(".")
            }
        }

    private fun randomMixedChars(
        rng: Random,
        length: Int,
    ): String =
        buildString(length) {
            repeat(length) {
                append(ADVERSARIAL_ALPHABET[rng.nextInt(ADVERSARIAL_ALPHABET.size)])
            }
        }

    private companion object {
        const val FUZZ_SEED = 0x5EED_A7L
        const val RANDOM_INPUT_COUNT = 550
        const val HUGE_INPUT_LENGTH = 10_240
        val ADVERSARIAL_ALPHABET =
            charArrayOf(
                'a',
                'Z',
                '0',
                '9',
                '.',
                '-',
                '_',
                '/',
                '\\',
                '%',
                '@',
                ':',
                '?',
                '#',
                '&',
                '=',
                '+',
                '"',
                '\'',
                ' ',
                '\t',
                '\n',
                '\r',
                '\u0000',
                '\u0007',
                '\u001B',
                '\u007F',
                '\u200B',
                '\u202E',
                '\uD800',
                '\uDC00',
                '\uDFFF',
                'x',
                'n',
                '-',
            )
    }
}
