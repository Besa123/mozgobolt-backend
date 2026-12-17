/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.domain.pagination.PaginationCursorError
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.time.Clock
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class AesGcmPaginationCursorCodec(
    masterSecret: String,
    private val ttl: Duration = DEFAULT_TTL,
    private val maxTokenLength: Int = DEFAULT_MAX_TOKEN_LENGTH,
    private val clock: Clock = Clock.systemUTC(),
    private val secureRandom: SecureRandom = SecureRandom(),
) : PaginationCursorCodec {
    private val masterKeyBytes: ByteArray = masterSecret.toByteArray(StandardCharsets.UTF_8)

    init {
        require(masterSecret.isNotBlank()) { "Pagination cursor masterSecret must not be blank" }
        require(!ttl.isNegative()) { "Pagination cursor ttl must not be negative" }
        require(maxTokenLength > 0) { "Pagination cursor maxTokenLength must be positive" }
    }

    override fun encode(
        payload: String,
        context: PaginationCursorContext,
    ): String {
        val expEpochSec = clock.instant().epochSecond + ttl.inWholeSeconds
        val plaintext = "$FORMAT_VERSION:$expEpochSec:$payload".toByteArray(StandardCharsets.UTF_8)
        val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(secureRandom::nextBytes)
        val keySpec = deriveAesKeySpec(salt)

        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(authenticatedData(context))
        val ctAndTag = cipher.doFinal(plaintext)

        return Base64.getUrlEncoder().withoutPadding().encodeToString(salt + nonce + ctAndTag)
    }

    override fun decode(
        token: String,
        context: PaginationCursorContext,
    ): AppResult<String, PaginationCursorError> {
        val decoded = decodeBase64TokenOrNull(token) ?: return AppResult.Error(PaginationCursorError.MALFORMED)
        val plaintext = decryptBytesOrNull(decoded, context) ?: return AppResult.Error(PaginationCursorError.MALFORMED)
        val (expEpochSec, payload) =
            parsePlaintextOrNull(plaintext) ?: return AppResult.Error(PaginationCursorError.MALFORMED)

        return if (clock.instant().epochSecond > expEpochSec) {
            AppResult.Error(PaginationCursorError.EXPIRED)
        } else {
            AppResult.Success(payload)
        }
    }

    private fun decodeBase64TokenOrNull(token: String): ByteArray? {
        if (token.isBlank() || token.length > maxTokenLength) return null
        if ('=' in token) return null
        return try {
            Base64
                .getUrlDecoder()
                .decode(token)
                .takeIf { it.size > SALT_BYTES + NONCE_BYTES + TAG_BYTES }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun decryptBytesOrNull(
        tokenBytes: ByteArray,
        context: PaginationCursorContext,
    ): String? {
        val salt = tokenBytes.copyOfRange(0, SALT_BYTES)
        val nonce = tokenBytes.copyOfRange(SALT_BYTES, SALT_BYTES + NONCE_BYTES)
        val ctAndTag = tokenBytes.copyOfRange(SALT_BYTES + NONCE_BYTES, tokenBytes.size)
        val keySpec = deriveAesKeySpec(salt)

        return try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(authenticatedData(context))
            cipher.doFinal(ctAndTag).toString(StandardCharsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun parsePlaintextOrNull(plaintext: String): Pair<Long, String>? {
        val parts = plaintext.split(':', limit = PLAINTEXT_PARTS)
        if (parts.size != PLAINTEXT_PARTS || parts[0] != FORMAT_VERSION) return null
        val expEpochSec: Long = parts[1].toLongOrNull() ?: return null
        val canonicalEpochSeconds = expEpochSec.toString()
        return if (canonicalEpochSeconds == parts[1]) expEpochSec to parts[2] else null
    }

    private fun deriveAesKeySpec(salt: ByteArray): SecretKeySpec {
        val extractMac = Mac.getInstance(HMAC_ALGORITHM)
        extractMac.init(SecretKeySpec(salt, HMAC_ALGORITHM))
        val prk = extractMac.doFinal(masterKeyBytes)
        val messageKey =
            try {
                val expandMac = Mac.getInstance(HMAC_ALGORITHM)
                expandMac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
                expandMac.doFinal(HKDF_INFO_BYTES + byteArrayOf(HKDF_EXPAND_COUNTER))
            } finally {
                prk.fill(0)
            }
        return try {
            SecretKeySpec(messageKey, "AES")
        } finally {
            messageKey.fill(0)
        }
    }

    private fun authenticatedData(context: PaginationCursorContext): ByteArray {
        val components =
            listOf(
                FORMAT_VERSION,
                context.endpoint,
                context.principalId.toString(),
                context.scopeKey,
                context.sortSpec,
            )
        val encodedComponents = components.map { it.toByteArray(StandardCharsets.UTF_8) }
        val totalSize = encodedComponents.sumOf { INT_BYTE_LENGTH + it.size }
        val buffer = ByteBuffer.allocate(totalSize)
        for (bytes in encodedComponents) {
            buffer.putInt(bytes.size)
            buffer.put(bytes)
        }
        return buffer.array()
    }

    private companion object {
        const val FORMAT_VERSION = "v1"
        const val PLAINTEXT_PARTS = 3
        const val DEFAULT_MAX_TOKEN_LENGTH = 512
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val HMAC_ALGORITHM = "HmacSHA256"
        const val HKDF_INFO = "mozgobolt-pagination-cursor-v1"
        const val HKDF_EXPAND_COUNTER: Byte = 0x01
        const val SALT_BYTES = 16
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val BITS_PER_BYTE = 8
        const val TAG_BYTES = TAG_BITS / BITS_PER_BYTE
        const val INT_BYTE_LENGTH = 4
        val DEFAULT_TTL = 60.minutes
        val HKDF_INFO_BYTES = HKDF_INFO.toByteArray(StandardCharsets.UTF_8)
    }
}
