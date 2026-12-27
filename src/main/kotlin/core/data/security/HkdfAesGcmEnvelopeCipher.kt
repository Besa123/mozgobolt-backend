/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Envelope cipher using HKDF-SHA256 per-message key derivation and AES-256-GCM.
 *
 * Wire format: `v2:<keyId>:<base64url(16B salt || 12B nonce || ciphertext || 16B tag)>`.
 * GCM AAD is bound to `v2:<keyId>:<context>`, preventing cross-row and cross-key-id transplants.
 */
class HkdfAesGcmEnvelopeCipher(
    private val activeKeyId: String,
    activeKeyMaterial: String,
    decryptionKeys: Map<String, String> = mapOf(activeKeyId to activeKeyMaterial),
    private val hkdfInfoPrefix: String,
    private val keyPurposeLabel: String = DEFAULT_KEY_PURPOSE_LABEL,
) {
    private val secureRandom = SecureRandom()
    private val decryptionKeyBytes: Map<String, ByteArray>
    private val activeKeyBytes: ByteArray

    init {
        validateKeyId(activeKeyId, keyPurposeLabel)
        require(activeKeyMaterial.isNotBlank()) { "Active $keyPurposeLabel key material must not be blank" }
        require(hkdfInfoPrefix.isNotBlank() && ':' !in hkdfInfoPrefix) {
            "HKDF info prefix must be non-blank and must not contain ':'"
        }
        decryptionKeys.forEach { (keyId, material) ->
            validateKeyId(keyId, keyPurposeLabel)
            require(material.isNotBlank()) { "$keyPurposeLabel key material for '$keyId' must not be blank" }
        }
        require(decryptionKeys[activeKeyId] == activeKeyMaterial) {
            "decryptionKeys['$activeKeyId'] must match activeKeyMaterial"
        }
        decryptionKeyBytes =
            decryptionKeys.mapValues { (_, material) ->
                material.toByteArray(StandardCharsets.UTF_8)
            }
        activeKeyBytes = decryptionKeyBytes.getValue(activeKeyId)
    }

    /** Encrypts [plaintext] using [context] as authenticated associated data. */
    fun encrypt(
        plaintext: String,
        context: String,
    ): String {
        val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(secureRandom::nextBytes)
        val keySpec =
            deriveMessageKeySpec(
                masterKeyBytes = activeKeyBytes,
                salt = salt,
                keyId = activeKeyId,
                context = context,
            )
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(authenticatedData(activeKeyId, context))

        val ctAndTag = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(salt + nonce + ctAndTag)
        return "$FORMAT_VERSION:$activeKeyId:$encoded"
    }

    /** Decrypts [ciphertext] using the same [context] supplied during encryption. */
    fun decrypt(
        ciphertext: String,
        context: String,
    ): String {
        val parts = ciphertext.split(':')
        require(parts.size == FORMAT_PARTS && parts[0] == FORMAT_VERSION) {
            "Invalid encrypted $keyPurposeLabel payload"
        }

        val keyId = parts[1]
        val masterKeyBytes = requireNotNull(decryptionKeyBytes[keyId]) { "Unknown $keyPurposeLabel key ID" }
        val payload = Base64.getUrlDecoder().decode(parts[2])
        require(payload.size > SALT_BYTES + NONCE_BYTES + TAG_BYTES) {
            "Invalid encrypted $keyPurposeLabel payload"
        }

        val salt = payload.copyOfRange(0, SALT_BYTES)
        val nonce = payload.copyOfRange(SALT_BYTES, SALT_BYTES + NONCE_BYTES)
        val encryptedPayload = payload.copyOfRange(SALT_BYTES + NONCE_BYTES, payload.size)
        val keySpec =
            deriveMessageKeySpec(
                masterKeyBytes = masterKeyBytes,
                salt = salt,
                keyId = keyId,
                context = context,
            )
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(authenticatedData(keyId, context))

        return cipher
            .doFinal(encryptedPayload)
            .toString(StandardCharsets.UTF_8)
    }

    private fun authenticatedData(
        keyId: String,
        context: String,
    ): ByteArray = "$FORMAT_VERSION:$keyId:$context".toByteArray(StandardCharsets.UTF_8)

    private fun deriveMessageKeySpec(
        masterKeyBytes: ByteArray,
        salt: ByteArray,
        keyId: String,
        context: String,
    ): SecretKeySpec {
        val messageKey =
            deriveMessageKey(
                masterKeyBytes = masterKeyBytes,
                salt = salt,
                keyId = keyId,
                context = context,
            )
        return try {
            SecretKeySpec(messageKey, "AES")
        } finally {
            messageKey.fill(0)
        }
    }

    private fun deriveMessageKey(
        masterKeyBytes: ByteArray,
        salt: ByteArray,
        keyId: String,
        context: String,
    ): ByteArray {
        val extractMac = Mac.getInstance(HMAC_ALGORITHM)
        extractMac.init(SecretKeySpec(salt, HMAC_ALGORITHM))
        val prk = extractMac.doFinal(masterKeyBytes)
        return try {
            val info = "$hkdfInfoPrefix:$keyId:$context".toByteArray(StandardCharsets.UTF_8)
            val expandMac = Mac.getInstance(HMAC_ALGORITHM)
            expandMac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
            expandMac.doFinal(info + byteArrayOf(HKDF_EXPAND_COUNTER))
        } finally {
            prk.fill(0)
        }
    }

    companion object {
        private const val DEFAULT_KEY_PURPOSE_LABEL = "envelope"
        private const val FORMAT_VERSION = "v2"
        private const val FORMAT_PARTS = 3
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val HKDF_EXPAND_COUNTER: Byte = 0x01
        private const val SALT_BYTES = 16
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val BITS_PER_BYTE = 8
        private const val TAG_BYTES = TAG_BITS / BITS_PER_BYTE

        /**
         * Creates a cipher that encrypts with [activeKeyId]/[activeKeyMaterial] and also
         * supports decrypting older ciphertexts encrypted under [previousKeys].
         */
        fun fromPreviousKeys(
            activeKeyId: String,
            activeKeyMaterial: String,
            previousKeys: Map<String, String>,
            hkdfInfoPrefix: String,
            keyPurposeLabel: String = DEFAULT_KEY_PURPOSE_LABEL,
        ): HkdfAesGcmEnvelopeCipher {
            val existing = previousKeys[activeKeyId]
            require(existing == null || existing == activeKeyMaterial) {
                "Previous $keyPurposeLabel key for '$activeKeyId' conflicts with active key material"
            }
            return HkdfAesGcmEnvelopeCipher(
                activeKeyId = activeKeyId,
                activeKeyMaterial = activeKeyMaterial,
                decryptionKeys = previousKeys + (activeKeyId to activeKeyMaterial),
                hkdfInfoPrefix = hkdfInfoPrefix,
                keyPurposeLabel = keyPurposeLabel,
            )
        }

        private fun validateKeyId(
            keyId: String,
            keyPurposeLabel: String,
        ) {
            require(keyId.isNotBlank() && keyId.trim() == keyId && ':' !in keyId) {
                "$keyPurposeLabel key ID must be non-blank, trimmed, and must not contain ':'"
            }
        }
    }
}
