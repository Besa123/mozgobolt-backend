/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import java.security.SecureRandom
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TotpGeneratorVerifierTest {
    private val totp = TotpGeneratorVerifier(SecureRandom())

    private fun rfc6238Sha1Base32Key(): String {
        val rawBytes = ByteArray(20) { index -> ('0' + ((index + 1) % 10)).code.toByte() }
        return totp.encodeBase32(rawBytes)
    }

    @Test
    fun `matches RFC 6238 Appendix B SHA-1 test vectors for 8-digit and 6-digit codes`() {
        val base32Key = rfc6238Sha1Base32Key()
        val vectors =
            listOf(
                Triple(59L, "94287082", "287082"),
                Triple(1_111_111_109L, "07081804", "081804"),
                Triple(1_111_111_111L, "14050471", "050471"),
                Triple(1_234_567_890L, "89005924", "005924"),
                Triple(2_000_000_000L, "69279037", "279037"),
            )

        for ((epochSeconds, expected8, expected6) in vectors) {
            val instant = Instant.ofEpochSecond(epochSeconds)
            assertEquals(expected8, totp.generateCode(base32Key, instant, digits = 8))
            assertEquals(expected6, totp.generateCode(base32Key, instant))
            val expectedStep = Math.floorDiv(epochSeconds, 30L)
            assertEquals(expectedStep, totp.verifyCode(base32Key, expected6, instant, lastUsedStep = null))
        }
    }

    @Test
    fun `accepts plus-or-minus 1 step skew and rejects outside window`() {
        val base32Key = totp.generateSecret()
        val center = Instant.ofEpochSecond(1_700_000_010L)
        val centerStep = Math.floorDiv(center.epochSecond, 30L)

        val prevStepCode = totp.generateCode(base32Key, center.minusSeconds(30))
        val currStepCode = totp.generateCode(base32Key, center)
        val nextStepCode = totp.generateCode(base32Key, center.plusSeconds(30))
        val twoBeforeCode = totp.generateCode(base32Key, center.minusSeconds(60))
        val twoAfterCode = totp.generateCode(base32Key, center.plusSeconds(60))

        assertEquals(centerStep - 1, totp.verifyCode(base32Key, prevStepCode, center, lastUsedStep = null))
        assertEquals(centerStep, totp.verifyCode(base32Key, currStepCode, center, lastUsedStep = null))
        assertEquals(centerStep + 1, totp.verifyCode(base32Key, nextStepCode, center, lastUsedStep = null))
        assertNull(totp.verifyCode(base32Key, twoBeforeCode, center, lastUsedStep = null))
        assertNull(totp.verifyCode(base32Key, twoAfterCode, center, lastUsedStep = null))
    }

    @Test
    fun `enforces monotonic lastUsedStep anti-replay and rejects malformed codes`() {
        val base32Key = totp.generateSecret()
        val now = Instant.ofEpochSecond(1_750_000_015L)
        val currentStep = Math.floorDiv(now.epochSecond, 30L)
        val prevCode = totp.generateCode(base32Key, now.minusSeconds(30))
        val currCode = totp.generateCode(base32Key, now)
        val nextCode = totp.generateCode(base32Key, now.plusSeconds(30))

        // Consuming currentStep rejects same step and earlier step, while allowing future step.
        assertEquals(currentStep, totp.verifyCode(base32Key, currCode, now, lastUsedStep = null))
        assertNull(totp.verifyCode(base32Key, currCode, now, lastUsedStep = currentStep))
        assertNull(totp.verifyCode(base32Key, prevCode, now, lastUsedStep = currentStep))
        assertEquals(currentStep + 1, totp.verifyCode(base32Key, nextCode, now, lastUsedStep = currentStep))

        // Malformed codes must return null (including non-ASCII Unicode digits).
        for (badCode in listOf("", "12345", "1234567", "12345a", " 12345", "\u0661\u0662\u0663\u0664\u0665\u0666")) {
            assertNull(totp.verifyCode(base32Key, badCode, now, lastUsedStep = null))
        }
        assertNull(totp.verifyCode("INVALID!BASE32", currCode, now, lastUsedStep = null))
    }

    @Test
    fun `base32 encodes and decodes arbitrary byte lengths and rejects invalid encodings`() {
        val rng = SecureRandom()
        for (length in 0..32) {
            val raw = ByteArray(length).also(rng::nextBytes)
            val encoded = totp.encodeBase32(raw)
            assertContentEquals(raw, totp.decodeBase32(encoded))
            assertContentEquals(raw, totp.decodeBase32(encoded.lowercase()))
        }

        // Valid RFC 4648 padded Base32 decodes cleanly.
        val oneByte = byteArrayOf(0x5A)
        val padded = totp.encodeBase32(oneByte) + "======"
        assertContentEquals(oneByte, totp.decodeBase32(padded))

        // Invalid Base32 inputs fail fast.
        for (bad in listOf("A", "AAA", "AAAAAA", "AB====", "ABC=DEFG", "1890====", "77")) {
            assertFailsWith<IllegalArgumentException>("Expected failure for Base32 '$bad'") {
                totp.decodeBase32(bad)
            }
        }
    }

    @Test
    fun `generates 160-bit secrets and RFC 3986 percent-encoded otpauth URIs`() {
        val generated = totp.generateSecret()
        assertEquals(32, generated.length)
        assertEquals(20, totp.decodeBase32(generated).size)

        val uri = totp.buildOtpAuthUri("Mozgo Bolt", "owner+shop@example.com", generated)
        assertEquals(
            "otpauth://totp/Mozgo%20Bolt:owner%2Bshop%40example.com" +
                "?secret=$generated&issuer=Mozgo%20Bolt&algorithm=SHA1&digits=6&period=30",
            uri,
        )

        assertFailsWith<IllegalArgumentException> {
            totp.buildOtpAuthUri("Bad:Issuer", "user@example.com", generated)
        }
        assertFailsWith<IllegalArgumentException> {
            totp.buildOtpAuthUri("MozgoBolt", "user\n@example.com", generated)
        }
    }

    @Test
    fun `generates 8 distinct 80-bit formatted recovery codes and normalizes user input`() {
        val codes = totp.generateRecoveryCodes()
        assertEquals(8, codes.size)
        assertEquals(8, codes.toSet().size)
        val pattern = Regex("^[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}$")
        for (code in codes) {
            assertTrue(pattern.matches(code), "Recovery code '$code' does not match XXXX-XXXX-XXXX-XXXX")
            val normalized = totp.normalizeRecoveryCode("  ${code.lowercase().replace("-", " - ")}  ")
            assertEquals(code.replace("-", ""), normalized)
            assertEquals(10, totp.decodeBase32(normalized).size)
        }
    }
}
