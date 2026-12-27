/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.security

/** Encrypts and decrypts user TOTP secrets bound to the owning user ID. */
interface TotpSecretCipher {
    /** Encrypts [plaintextSecret] for [userId] with AAD preventing cross-user ciphertext transplants. */
    fun encrypt(
        userId: Long,
        plaintextSecret: String,
    ): String

    /** Decrypts [ciphertext] and verifies its authenticated binding to [userId]. */
    fun decrypt(
        userId: Long,
        ciphertext: String,
    ): String
}
