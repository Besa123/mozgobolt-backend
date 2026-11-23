/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.security

import com.mozgobolt.feature.user.domain.EmailTokenCipher
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class UserEmailTokenCipherI(
    private val activeKeyId: String,
    activeKeyMaterial: String,
    decryptionKeys: Map<String, String> = mapOf(activeKeyId to activeKeyMaterial),
) : EmailTokenCipher {
    private val secureRandom = SecureRandom()
    private val decryptionKeyBytes: Map<String, ByteArray>
    private val activeKeyBytes: ByteArray

    init {
        validateKeyId(activeKeyId)
        require(activeKeyMaterial.isNotBlank()) { "Active email outbox key material must not be blank" }
        decryptionKeys.forEach { (keyId, material) ->
            validateKeyId(keyId)
            require(material.isNotBlank()) { "Email outbox key material for '$keyId' must not be blank" }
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

    constructor(masterKeyMaterial: String) : this(DEFAULT_KEY_ID, masterKeyMaterial)

    override fun encrypt(
        token: String,
        context: String,
    ): String {
        val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(secureRandom::nextBytes)
        val messageKey =
            deriveMessageKey(
                masterKeyBytes = activeKeyBytes,
                salt = salt,
                keyId = activeKeyId,
                context = context,
            )
        val keySpec =
            try {
                SecretKeySpec(messageKey, "AES")
            } finally {
                messageKey.fill(0)
            }
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(authenticatedData(activeKeyId, context))

        val ctAndTag = cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(salt + nonce + ctAndTag)
        return "$FORMAT_VERSION:$activeKeyId:$encoded"
    }

    override fun decrypt(
        ciphertext: String,
        context: String,
    ): String {
        val parts = ciphertext.split(':')
        require(parts.size == FORMAT_PARTS && parts[0] == FORMAT_VERSION) { "Invalid encrypted email token" }

        val keyId = parts[1]
        val masterKeyBytes = requireNotNull(decryptionKeyBytes[keyId]) { "Unknown email outbox key ID" }
        val payload = Base64.getUrlDecoder().decode(parts[2])
        require(payload.size > SALT_BYTES + NONCE_BYTES + TAG_BYTES) { "Invalid encrypted email token" }

        val salt = payload.copyOfRange(0, SALT_BYTES)
        val nonce = payload.copyOfRange(SALT_BYTES, SALT_BYTES + NONCE_BYTES)
        val encryptedToken = payload.copyOfRange(SALT_BYTES + NONCE_BYTES, payload.size)
        val messageKey =
            deriveMessageKey(
                masterKeyBytes = masterKeyBytes,
                salt = salt,
                keyId = keyId,
                context = context,
            )
        val keySpec =
            try {
                SecretKeySpec(messageKey, "AES")
            } finally {
                messageKey.fill(0)
            }
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(authenticatedData(keyId, context))

        return cipher
            .doFinal(encryptedToken)
            .toString(StandardCharsets.UTF_8)
    }

    private fun authenticatedData(
        keyId: String,
        context: String,
    ): ByteArray = "$FORMAT_VERSION:$keyId:$context".toByteArray(StandardCharsets.UTF_8)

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
            val info = "$HKDF_INFO_PREFIX:$keyId:$context".toByteArray(StandardCharsets.UTF_8)
            val expandMac = Mac.getInstance(HMAC_ALGORITHM)
            expandMac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
            expandMac.doFinal(info + byteArrayOf(HKDF_EXPAND_COUNTER))
        } finally {
            prk.fill(0)
        }
    }

    private fun validateKeyId(keyId: String) {
        require(keyId.isNotBlank() && keyId.trim() == keyId && ':' !in keyId) {
            "Email outbox key ID must be non-blank, trimmed, and must not contain ':'"
        }
    }

    private companion object {
        const val DEFAULT_KEY_ID = "v1"
        const val FORMAT_VERSION = "v2"
        const val FORMAT_PARTS = 3
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val HMAC_ALGORITHM = "HmacSHA256"
        const val HKDF_INFO_PREFIX = "mozgo-email-outbox-v2"
        const val HKDF_EXPAND_COUNTER: Byte = 0x01
        const val SALT_BYTES = 16
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = TAG_BITS / 8
    }
}
