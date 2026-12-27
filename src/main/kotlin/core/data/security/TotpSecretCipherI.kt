/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.TotpSecretCipher

/**
 * Encrypts and decrypts per-user TOTP secrets with [HkdfAesGcmEnvelopeCipher],
 * binding GCM AAD to `v2:<keyId>:user:<userId>:totp`.
 */
class TotpSecretCipherI(
    activeKeyId: String,
    activeKeyMaterial: String,
    previousKeys: Map<String, String> = emptyMap(),
) : TotpSecretCipher {
    private val envelopeCipher =
        HkdfAesGcmEnvelopeCipher.fromPreviousKeys(
            activeKeyId = activeKeyId,
            activeKeyMaterial = activeKeyMaterial,
            previousKeys = previousKeys,
            hkdfInfoPrefix = HKDF_INFO_PREFIX,
            keyPurposeLabel = KEY_PURPOSE_LABEL,
        )

    constructor(masterKeyMaterial: String) : this(DEFAULT_KEY_ID, masterKeyMaterial)

    override fun encrypt(
        userId: Long,
        plaintextSecret: String,
    ): String {
        require(userId > 0L) { "User ID must be positive" }
        require(plaintextSecret.isNotBlank()) { "TOTP secret must not be blank" }
        return envelopeCipher.encrypt(plaintext = plaintextSecret, context = aadContext(userId))
    }

    override fun decrypt(
        userId: Long,
        ciphertext: String,
    ): String {
        require(userId > 0L) { "User ID must be positive" }
        return envelopeCipher.decrypt(ciphertext = ciphertext, context = aadContext(userId))
    }

    private fun aadContext(userId: Long): String = "user:$userId:totp"

    private companion object {
        const val DEFAULT_KEY_ID = "v1"
        const val HKDF_INFO_PREFIX = "mozgo-totp-secret-v2"
        const val KEY_PURPOSE_LABEL = "TOTP encryption"
    }
}
