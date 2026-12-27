/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.utility.functions.runSyncCatching
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val HMAC_SHA1_ALGORITHM = "HmacSHA1"
private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
private const val ASCII_TABLE_SIZE = 128
private const val SECRET_BYTES = 20
private const val RECOVERY_CODE_BYTES = 10
private const val DEFAULT_RECOVERY_CODE_COUNT = 8
private const val RECOVERY_CODE_GROUP_SIZE = 4
private const val DEFAULT_DIGITS = 6
private const val MIN_DIGITS = 6
private const val MAX_DIGITS = 8
private const val PERIOD_SECONDS = 30L
private const val SKEW_STEPS = 1L
private const val BYTE_MASK = 0xFF
private const val BASE32_MASK = 0x1F
private const val BASE32_BITS_PER_CHAR = 5
private const val BITS_PER_BYTE = 8
private const val BASE32_BLOCK_CHARS = 8
private const val HOTP_SIGN_MASK = 0x7F
private const val HOTP_OFFSET_MASK = 0x0F
private const val SHIFT_24 = 24
private const val SHIFT_16 = 16
private const val SHIFT_8 = 8
private const val OFFSET_THREE = 3
private const val OTP_COUNTER_BYTES = 8
private val POWERS_OF_TEN =
    intArrayOf(1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000)
private val VALID_BASE32_PAD_COUNTS = setOf(0, 1, 3, 4, 6)
private val VALID_UNPADDED_MOD_LENGTHS = setOf(0, 2, 4, 5, 7)

private val BASE32_DECODE_MAP: IntArray =
    IntArray(ASCII_TABLE_SIZE) { -1 }.apply {
        BASE32_ALPHABET.forEachIndexed { index, ch ->
            this[ch.code] = index
        }
    }

/**
 * RFC 6238 TOTP generator and verifier (`HmacSHA1`, 6 digits, 30s period, `+-1` step skew)
 * with RFC 4648 Base32 secret encoding, monotonic anti-replay enforcement, `otpauth://` URI
 * formatting, and 80-bit CSPRNG recovery code generation.
 */
class TotpGeneratorVerifier(
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    /** Generates a 160-bit (20-byte) CSPRNG secret encoded as unpadded RFC 4648 Base32. */
    fun generateSecret(): String {
        val raw = ByteArray(SECRET_BYTES).also(secureRandom::nextBytes)
        return try {
            encodeBase32(raw)
        } finally {
            raw.fill(0)
        }
    }

    /** Generates a TOTP code for [base32Secret] at [now] with [digits] length (default 6). */
    fun generateCode(
        base32Secret: String,
        now: Instant,
        digits: Int = DEFAULT_DIGITS,
    ): String {
        require(digits in MIN_DIGITS..MAX_DIGITS) { "TOTP digits must be between $MIN_DIGITS and $MAX_DIGITS" }
        val secretBytes = decodeBase32(base32Secret)
        require(secretBytes.isNotEmpty()) { "TOTP secret must not be empty" }
        return try {
            val step = Math.floorDiv(now.epochSecond, PERIOD_SECONDS)
            generateCodeForStep(secretBytes, step, digits)
        } finally {
            secretBytes.fill(0)
        }
    }

    /**
     * Verifies a 6-digit TOTP [code] against [base32Secret] within `+-1` 30-second steps of [now],
     * enforcing monotonic anti-replay (`matchedStep > lastUsedStep`). Returns the matched step or `null`.
     */
    fun verifyCode(
        base32Secret: String,
        code: String,
        now: Instant,
        lastUsedStep: Long?,
    ): Long? {
        if (code.length != DEFAULT_DIGITS || !code.all { ch -> ch in '0'..'9' }) {
            return null
        }
        val secretBytes =
            runSyncCatching { decodeBase32(base32Secret) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: return null

        val currentStep = Math.floorDiv(now.epochSecond, PERIOD_SECONDS)
        val codeBytes = code.toByteArray(StandardCharsets.US_ASCII)
        return try {
            findMatchingTotpStep(secretBytes, codeBytes, currentStep, lastUsedStep)
        } finally {
            secretBytes.fill(0)
        }
    }

    /** Builds a standard `otpauth://totp/...` enrollment URI with RFC 3986 percent-encoding. */
    fun buildOtpAuthUri(
        issuer: String,
        accountLabel: String,
        base32Secret: String,
    ): String {
        require(issuer.isNotBlank()) { "TOTP issuer must not be blank" }
        require(issuer.none(Char::isISOControl) && ':' !in issuer) {
            "TOTP issuer must not contain control characters or colons"
        }
        require(accountLabel.isNotBlank() && accountLabel.none(Char::isISOControl)) {
            "TOTP accountLabel must be non-blank without control characters"
        }
        val normalizedSecret = base32Secret.trim().uppercase(Locale.ROOT)
        val decodedSecret = decodeBase32(normalizedSecret)
        require(decodedSecret.isNotEmpty()) { "TOTP secret must not be empty" }
        decodedSecret.fill(0)

        val encodedIssuer = URLEncoder.encode(issuer, StandardCharsets.UTF_8).replace("+", "%20")
        val encodedLabel = URLEncoder.encode(accountLabel, StandardCharsets.UTF_8).replace("+", "%20")
        return "otpauth://totp/$encodedIssuer:$encodedLabel" +
            "?secret=$normalizedSecret&issuer=$encodedIssuer" +
            "&algorithm=SHA1&digits=$DEFAULT_DIGITS&period=$PERIOD_SECONDS"
    }

    /** Generates [count] distinct 80-bit CSPRNG Base32 recovery codes formatted `XXXX-XXXX-XXXX-XXXX`. */
    fun generateRecoveryCodes(count: Int = DEFAULT_RECOVERY_CODE_COUNT): List<String> {
        require(count > 0) { "Recovery code count must be positive" }
        val codes = LinkedHashSet<String>(count)
        val raw = ByteArray(RECOVERY_CODE_BYTES)
        try {
            while (codes.size < count) {
                secureRandom.nextBytes(raw)
                val formatted = encodeBase32(raw).chunked(RECOVERY_CODE_GROUP_SIZE).joinToString("-")
                codes.add(formatted)
            }
        } finally {
            raw.fill(0)
        }
        return codes.toList()
    }

    /** Normalizes a user-entered recovery code by stripping whitespace and hyphens and uppercasing. */
    fun normalizeRecoveryCode(rawCode: String): String =
        rawCode.filter { ch -> !ch.isWhitespace() && ch != '-' }.uppercase(Locale.ROOT)

    /** Encodes [bytes] using unpadded RFC 4648 Base32 (`A-Z`, `2-7`). */
    fun encodeBase32(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val estimatedLength = ((bytes.size * BITS_PER_BYTE) + BASE32_BITS_PER_CHAR - 1) / BASE32_BITS_PER_CHAR
        val output = StringBuilder(estimatedLength)
        var buffer = 0
        var bitsLeft = 0
        for (byte in bytes) {
            buffer = (buffer shl BITS_PER_BYTE) or (byte.toInt() and BYTE_MASK)
            bitsLeft += BITS_PER_BYTE
            while (bitsLeft >= BASE32_BITS_PER_CHAR) {
                val shift = bitsLeft - BASE32_BITS_PER_CHAR
                val index = (buffer ushr shift) and BASE32_MASK
                output.append(BASE32_ALPHABET[index])
                bitsLeft -= BASE32_BITS_PER_CHAR
            }
        }
        if (bitsLeft > 0) {
            val shift = BASE32_BITS_PER_CHAR - bitsLeft
            val index = (buffer shl shift) and BASE32_MASK
            output.append(BASE32_ALPHABET[index])
        }
        return output.toString()
    }

    /** Decodes an RFC 4648 Base32 string (case-insensitive, optional valid `=` padding). */
    fun decodeBase32(encoded: String): ByteArray {
        val unpadded = stripAndValidateBase32Padding(encoded.trim().uppercase(Locale.ROOT))
        if (unpadded.isEmpty()) return ByteArray(0)
        val totalBits = unpadded.length * BASE32_BITS_PER_CHAR
        val output = ByteArray(totalBits / BITS_PER_BYTE)
        var buffer = 0
        var bitsLeft = 0
        var outIndex = 0
        for (ch in unpadded) {
            val value = if (ch.code < ASCII_TABLE_SIZE) BASE32_DECODE_MAP[ch.code] else -1
            require(value >= 0) { "Invalid Base32 character" }
            buffer = (buffer shl BASE32_BITS_PER_CHAR) or value
            bitsLeft += BASE32_BITS_PER_CHAR
            if (bitsLeft >= BITS_PER_BYTE) {
                val shift = bitsLeft - BITS_PER_BYTE
                output[outIndex++] = ((buffer ushr shift) and BYTE_MASK).toByte()
                bitsLeft -= BITS_PER_BYTE
            }
        }
        val trailingMask = (1 shl bitsLeft) - 1
        val trailingBits = buffer and trailingMask
        require(trailingBits == 0) { "Non-canonical Base32 trailing padding bits" }
        return output
    }
}

private fun generateCodeForStep(
    secretBytes: ByteArray,
    step: Long,
    digits: Int,
): String {
    val counterBytes = ByteBuffer.allocate(OTP_COUNTER_BYTES).putLong(step).array()
    val mac = Mac.getInstance(HMAC_SHA1_ALGORITHM)
    mac.init(SecretKeySpec(secretBytes, HMAC_SHA1_ALGORITHM))
    val hmac = mac.doFinal(counterBytes)

    val offset = hmac[hmac.lastIndex].toInt() and HOTP_OFFSET_MASK
    val binary =
        ((hmac[offset].toInt() and HOTP_SIGN_MASK) shl SHIFT_24) or
            ((hmac[offset + 1].toInt() and BYTE_MASK) shl SHIFT_16) or
            ((hmac[offset + 2].toInt() and BYTE_MASK) shl SHIFT_8) or
            (hmac[offset + OFFSET_THREE].toInt() and BYTE_MASK)
    val otp = binary % POWERS_OF_TEN[digits]
    return otp.toString().padStart(digits, '0')
}

private fun stripAndValidateBase32Padding(normalized: String): String {
    if (normalized.isEmpty()) return ""
    val firstPad = normalized.indexOf('=')
    val unpadded =
        if (firstPad == -1) {
            normalized
        } else {
            require(normalized.length % BASE32_BLOCK_CHARS == 0) { "Invalid padded Base32 length" }
            val padCount = normalized.length - firstPad
            require(padCount in VALID_BASE32_PAD_COUNTS) { "Invalid Base32 padding count" }
            require(normalized.substring(firstPad).all { ch -> ch == '=' }) {
                "Non-trailing Base32 padding character"
            }
            normalized.substring(0, firstPad)
        }
    require(unpadded.length % BASE32_BLOCK_CHARS in VALID_UNPADDED_MOD_LENGTHS) {
        "Invalid Base32 data length"
    }
    return unpadded
}

private fun findMatchingTotpStep(
    secretBytes: ByteArray,
    codeBytes: ByteArray,
    currentStep: Long,
    lastUsedStep: Long?,
): Long? {
    var matchedStep: Long? = null
    for (offset in -SKEW_STEPS..SKEW_STEPS) {
        val step = currentStep + offset
        val expectedBytes =
            generateCodeForStep(secretBytes, step, DEFAULT_DIGITS).toByteArray(StandardCharsets.US_ASCII)
        val isMatch = MessageDigest.isEqual(codeBytes, expectedBytes)
        val isFresh = lastUsedStep == null || step > lastUsedStep
        val isCandidate = isMatch && isFresh
        if (isCandidate && matchedStep == null) {
            matchedStep = step
        }
    }
    return matchedStep
}
