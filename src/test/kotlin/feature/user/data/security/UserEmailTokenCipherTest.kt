/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.security

import com.mozgobolt.feature.user.domain.model.UserEmailType
import com.mozgobolt.feature.user.domain.model.userEmailOutboxEncryptionContext
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UserEmailTokenCipherTest {
    @Test
    fun `encrypted tokens round trip with v2 kid prefix and fresh per-message HKDF salt`() {
        val masterKey = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val cipher = UserEmailTokenCipherI(masterKey)
        val rawToken = "email-token-${UUID.randomUUID()}"
        val context = userEmailOutboxEncryptionContext(42, UserEmailType.PASSWORD_RESET, "hashed-token")

        val firstEncrypted = cipher.encrypt(rawToken, context)
        val secondEncrypted = cipher.encrypt(rawToken, context)

        assertTrue(firstEncrypted.startsWith("v2:v1:"))
        assertTrue(secondEncrypted.startsWith("v2:v1:"))
        assertFalse(firstEncrypted.contains(rawToken))
        assertEquals(rawToken, cipher.decrypt(firstEncrypted, context))
        assertEquals(rawToken, cipher.decrypt(secondEncrypted, context))
        assertNotEquals(firstEncrypted, secondEncrypted, "each encryption must use a fresh salt and nonce")

        val firstSalt = Base64.getUrlDecoder().decode(firstEncrypted.split(':')[2]).copyOfRange(0, 16)
        val secondSalt = Base64.getUrlDecoder().decode(secondEncrypted.split(':')[2]).copyOfRange(0, 16)
        assertFalse(firstSalt.contentEquals(secondSalt), "each encryption must use a distinct 16-byte HKDF salt")
    }

    @Test
    fun `key rotation decrypts prior kid while listed and fails closed once removed`() {
        val keyV1 = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val keyV2 = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val context = userEmailOutboxEncryptionContext(7, UserEmailType.VERIFICATION, "token-hash")
        val rawToken = "verify-${UUID.randomUUID()}"

        val cipherV1 = UserEmailTokenCipherI(activeKeyId = "v1", activeKeyMaterial = keyV1)
        val encryptedWithV1 = cipherV1.encrypt(rawToken, context)
        assertTrue(encryptedWithV1.startsWith("v2:v1:"))

        val rotatedCipher =
            UserEmailTokenCipherI(
                activeKeyId = "v2",
                activeKeyMaterial = keyV2,
                decryptionKeys = mapOf("v1" to keyV1, "v2" to keyV2),
            )
        assertEquals(rawToken, rotatedCipher.decrypt(encryptedWithV1, context))
        val encryptedWithV2 = rotatedCipher.encrypt(rawToken, context)
        assertTrue(encryptedWithV2.startsWith("v2:v2:"))
        assertEquals(rawToken, rotatedCipher.decrypt(encryptedWithV2, context))

        val cipherV2Only = UserEmailTokenCipherI(activeKeyId = "v2", activeKeyMaterial = keyV2)
        assertFailsWith<IllegalArgumentException> {
            cipherV2Only.decrypt(encryptedWithV1, context)
        }
        assertEquals(rawToken, cipherV2Only.decrypt(encryptedWithV2, context))

        val sameSecretOtherKid =
            UserEmailTokenCipherI(
                activeKeyId = "v2",
                activeKeyMaterial = keyV1,
                decryptionKeys = mapOf("v1" to keyV1, "v2" to keyV1),
            )
        val swappedKidHeader = "v2:v2:${encryptedWithV1.split(':')[2]}"
        assertFailsWith<AEADBadTagException> {
            sameSecretOtherKid.decrypt(swappedKidHeader, context)
        }
    }

    @Test
    fun `ciphertext cannot be moved to another user or email type`() {
        val cipher = UserEmailTokenCipherI("${UUID.randomUUID()}-${UUID.randomUUID()}")
        val encrypted =
            cipher.encrypt(
                "email-token-${UUID.randomUUID()}",
                userEmailOutboxEncryptionContext(42, UserEmailType.PASSWORD_RESET, "hashed-token"),
            )

        assertFailsWith<AEADBadTagException> {
            cipher.decrypt(
                encrypted,
                userEmailOutboxEncryptionContext(43, UserEmailType.PASSWORD_RESET, "hashed-token"),
            )
        }
        assertFailsWith<AEADBadTagException> {
            cipher.decrypt(
                encrypted,
                userEmailOutboxEncryptionContext(42, UserEmailType.VERIFICATION, "hashed-token"),
            )
        }
    }

    @Test
    fun `tampered ciphertext and mismatched master key material are rejected`() {
        val context = userEmailOutboxEncryptionContext(42, UserEmailType.VERIFICATION, "hashed-token")
        val firstKey = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val secondKey = "${UUID.randomUUID()}-${UUID.randomUUID()}"
        val encrypted = UserEmailTokenCipherI(firstKey).encrypt("token-${UUID.randomUUID()}", context)

        assertFailsWith<AEADBadTagException> {
            UserEmailTokenCipherI(secondKey).decrypt(encrypted, context)
        }

        val parts = encrypted.split(':')
        val decoded = Base64.getUrlDecoder().decode(parts[2])
        decoded[decoded.lastIndex] = (decoded.last().toInt() xor 0x01).toByte()
        val tampered = "${parts[0]}:${parts[1]}:${Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)}"
        assertFailsWith<AEADBadTagException> {
            UserEmailTokenCipherI(firstKey).decrypt(tampered, context)
        }
    }

    @Test
    fun `constructor rejects invalid key ids and mismatched decryption key maps`() {
        val validKey = UUID.randomUUID().toString()
        assertFailsWith<IllegalArgumentException> { UserEmailTokenCipherI("   ") }
        assertFailsWith<IllegalArgumentException> { UserEmailTokenCipherI("v1:bad", validKey) }
        assertFailsWith<IllegalArgumentException> { UserEmailTokenCipherI(" v1", validKey) }
        assertFailsWith<IllegalArgumentException> {
            UserEmailTokenCipherI(
                activeKeyId = "v1",
                activeKeyMaterial = validKey,
                decryptionKeys = mapOf("v2" to validKey),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            UserEmailTokenCipherI(
                activeKeyId = "v1",
                activeKeyMaterial = validKey,
                decryptionKeys = mapOf("v1" to UUID.randomUUID().toString()),
            )
        }
    }
}
