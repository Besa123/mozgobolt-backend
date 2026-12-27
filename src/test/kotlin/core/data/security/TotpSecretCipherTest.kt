/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TotpSecretCipherTest {
    private val secureRandom = SecureRandom()

    private fun newKeyMaterial(): String {
        val raw = ByteArray(32).also(secureRandom::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    private fun newTotpSecret(): String =
        Base64
            .getEncoder()
            .withoutPadding()
            .encodeToString(ByteArray(20).also(secureRandom::nextBytes))

    @Test
    fun `totp secrets round trip with v2 kid prefix and fresh per-message salt and nonce`() {
        val cipher = TotpSecretCipherI(newKeyMaterial())
        val secret = newTotpSecret()

        val firstEncrypted = cipher.encrypt(userId = 42L, plaintextSecret = secret)
        val secondEncrypted = cipher.encrypt(userId = 42L, plaintextSecret = secret)

        assertTrue(firstEncrypted.startsWith("v2:v1:"))
        assertTrue(secondEncrypted.startsWith("v2:v1:"))
        assertFalse(firstEncrypted.contains(secret))
        assertEquals(secret, cipher.decrypt(userId = 42L, ciphertext = firstEncrypted))
        assertEquals(secret, cipher.decrypt(userId = 42L, ciphertext = secondEncrypted))
        assertNotEquals(firstEncrypted, secondEncrypted)

        val firstSalt = Base64.getUrlDecoder().decode(firstEncrypted.split(':')[2]).copyOfRange(0, 16)
        val secondSalt = Base64.getUrlDecoder().decode(secondEncrypted.split(':')[2]).copyOfRange(0, 16)
        assertFalse(firstSalt.contentEquals(secondSalt))
    }

    @Test
    fun `key rotation decrypts prior kid via previousKeys and fails closed once removed`() {
        val keyV1 = newKeyMaterial()
        val keyV2 = newKeyMaterial()
        val secret = newTotpSecret()

        val cipherV1 = TotpSecretCipherI(activeKeyId = "v1", activeKeyMaterial = keyV1)
        val encryptedWithV1 = cipherV1.encrypt(userId = 7L, plaintextSecret = secret)
        assertTrue(encryptedWithV1.startsWith("v2:v1:"))

        val rotatedCipher =
            TotpSecretCipherI(
                activeKeyId = "v2",
                activeKeyMaterial = keyV2,
                previousKeys = mapOf("v1" to keyV1),
            )
        assertEquals(secret, rotatedCipher.decrypt(userId = 7L, ciphertext = encryptedWithV1))

        val encryptedWithV2 = rotatedCipher.encrypt(userId = 7L, plaintextSecret = secret)
        assertTrue(encryptedWithV2.startsWith("v2:v2:"))
        assertEquals(secret, rotatedCipher.decrypt(userId = 7L, ciphertext = encryptedWithV2))

        val cipherV2Only = TotpSecretCipherI(activeKeyId = "v2", activeKeyMaterial = keyV2)
        assertFailsWith<IllegalArgumentException> {
            cipherV2Only.decrypt(userId = 7L, ciphertext = encryptedWithV1)
        }
        assertEquals(secret, cipherV2Only.decrypt(userId = 7L, ciphertext = encryptedWithV2))

        val sameSecretDifferentKid =
            TotpSecretCipherI(
                activeKeyId = "v2",
                activeKeyMaterial = keyV1,
                previousKeys = mapOf("v1" to keyV1),
            )
        val swappedKidHeader = "v2:v2:${encryptedWithV1.split(':')[2]}"
        assertFailsWith<AEADBadTagException> {
            sameSecretDifferentKid.decrypt(userId = 7L, ciphertext = swappedKidHeader)
        }
    }

    @Test
    fun `cross-user ciphertext transplant and tampered ciphertexts are rejected`() {
        val key = newKeyMaterial()
        val otherKey = newKeyMaterial()
        val cipher = TotpSecretCipherI(key)
        val secret = newTotpSecret()
        val encrypted = cipher.encrypt(userId = 42L, plaintextSecret = secret)

        assertFailsWith<AEADBadTagException> {
            cipher.decrypt(userId = 43L, ciphertext = encrypted)
        }
        assertFailsWith<AEADBadTagException> {
            TotpSecretCipherI(otherKey).decrypt(userId = 42L, ciphertext = encrypted)
        }

        val parts = encrypted.split(':')
        val decoded = Base64.getUrlDecoder().decode(parts[2])
        decoded[decoded.lastIndex] = (decoded.last().toInt() xor 0x01).toByte()
        val tamperedTag = "${parts[0]}:${parts[1]}:${Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)}"
        assertFailsWith<AEADBadTagException> {
            cipher.decrypt(userId = 42L, ciphertext = tamperedTag)
        }

        val ciphertextFlipped = Base64.getUrlDecoder().decode(parts[2])
        ciphertextFlipped[16 + 12] = (ciphertextFlipped[16 + 12].toInt() xor 0x01).toByte()
        val tamperedCiphertext =
            "${parts[0]}:${parts[1]}:${Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertextFlipped)}"
        assertFailsWith<AEADBadTagException> {
            cipher.decrypt(userId = 42L, ciphertext = tamperedCiphertext)
        }

        listOf("", "v1:v1:abc", "v2:v1:not!base64!", "v2:v1:", "plain").forEach { garbage ->
            val ex = assertFailsWith<IllegalArgumentException> { cipher.decrypt(userId = 42L, ciphertext = garbage) }
            assertFalse((ex.message ?: "").contains(secret))
        }
    }

    @Test
    fun `domain separation prevents decrypting email outbox envelopes as TOTP secrets`() {
        val sharedKey = newKeyMaterial()
        val emailCipher =
            HkdfAesGcmEnvelopeCipher(
                activeKeyId = "v1",
                activeKeyMaterial = sharedKey,
                hkdfInfoPrefix = "mozgo-email-outbox-v2",
            )
        val totpCipher = TotpSecretCipherI(activeKeyId = "v1", activeKeyMaterial = sharedKey)
        val emailEnvelope = emailCipher.encrypt(plaintext = newTotpSecret(), context = "user:42:totp")

        assertFailsWith<AEADBadTagException> {
            totpCipher.decrypt(userId = 42L, ciphertext = emailEnvelope)
        }
    }

    @Test
    fun `rejects invalid user ids, blank secrets, invalid key ids, and conflicting previous keys`() {
        val keyA = UUID.randomUUID().toString()
        val keyB = UUID.randomUUID().toString()
        val cipher = TotpSecretCipherI(keyA)

        assertFailsWith<IllegalArgumentException> { cipher.encrypt(userId = 0L, plaintextSecret = newTotpSecret()) }
        assertFailsWith<IllegalArgumentException> { cipher.encrypt(userId = -5L, plaintextSecret = newTotpSecret()) }
        assertFailsWith<IllegalArgumentException> { cipher.encrypt(userId = 1L, plaintextSecret = "   ") }
        assertFailsWith<IllegalArgumentException> { cipher.decrypt(userId = 0L, ciphertext = "v2:v1:abc") }

        assertFailsWith<IllegalArgumentException> { TotpSecretCipherI("   ") }
        assertFailsWith<IllegalArgumentException> { TotpSecretCipherI("v1:bad", keyA) }
        assertFailsWith<IllegalArgumentException> { TotpSecretCipherI(" v1", keyA) }
        assertFailsWith<IllegalArgumentException> {
            TotpSecretCipherI(
                activeKeyId = "v1",
                activeKeyMaterial = keyA,
                previousKeys = mapOf("v1" to keyB),
            )
        }
    }
}
