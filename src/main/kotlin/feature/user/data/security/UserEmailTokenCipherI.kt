/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.security

import com.mozgobolt.core.data.security.HkdfAesGcmEnvelopeCipher
import com.mozgobolt.feature.user.domain.EmailTokenCipher

class UserEmailTokenCipherI(
    activeKeyId: String,
    activeKeyMaterial: String,
    decryptionKeys: Map<String, String> = mapOf(activeKeyId to activeKeyMaterial),
) : EmailTokenCipher {
    private val envelopeCipher =
        HkdfAesGcmEnvelopeCipher(
            activeKeyId = activeKeyId,
            activeKeyMaterial = activeKeyMaterial,
            decryptionKeys = decryptionKeys,
            hkdfInfoPrefix = HKDF_INFO_PREFIX,
            keyPurposeLabel = KEY_PURPOSE_LABEL,
        )

    constructor(masterKeyMaterial: String) : this(DEFAULT_KEY_ID, masterKeyMaterial)

    override fun encrypt(
        token: String,
        context: String,
    ): String = envelopeCipher.encrypt(plaintext = token, context = context)

    override fun decrypt(
        ciphertext: String,
        context: String,
    ): String = envelopeCipher.decrypt(ciphertext = ciphertext, context = context)

    private companion object {
        const val DEFAULT_KEY_ID = "v1"
        const val HKDF_INFO_PREFIX = "mozgo-email-outbox-v2"
        const val KEY_PURPOSE_LABEL = "email outbox"
    }
}
