/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.InvalidKeySpecException
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

private const val ALGORITHM_ED25519 = "Ed25519"
private const val PEM_BEGIN_PREFIX = "-----BEGIN "
private const val PKCS8_PEM_HEADER_LABEL = "PRIVATE KEY"
private const val X509_PEM_HEADER_LABEL = "PUBLIC KEY"
private val KEY_PAIR_PROBE = "mozgobolt-ed25519-keypair-probe".toByteArray(Charsets.UTF_8)

/** Encodes, decodes, generates, and verifies JCA Ed25519 keys for JWT signing. */
object Ed25519KeyCodec {
    /** Generates an ephemeral Ed25519 key pair using the JVM JCA provider. */
    fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance(ALGORITHM_ED25519).generateKeyPair()

    /** Encodes a PKCS#8 Ed25519 private key as unchunked Base64. */
    fun encodePrivateKeyBase64(privateKey: PrivateKey): String = Base64.getEncoder().encodeToString(privateKey.encoded)

    /** Encodes an X.509 Ed25519 public key as unchunked Base64. */
    fun encodePublicKeyBase64(publicKey: PublicKey): String = Base64.getEncoder().encodeToString(publicKey.encoded)

    /** Decodes a Base64 or PEM PKCS#8 Ed25519 private key. */
    fun decodePrivateKey(encoded: String): PrivateKey {
        val keyBytes = decodeKeyBytes(encoded, PKCS8_PEM_HEADER_LABEL)
        return try {
            KeyFactory.getInstance(ALGORITHM_ED25519).generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        } catch (ex: InvalidKeySpecException) {
            throw IllegalArgumentException("Invalid Ed25519 PKCS#8 private key", ex)
        }
    }

    /** Decodes a Base64 or PEM X.509 Ed25519 public key. */
    fun decodePublicKey(encoded: String): PublicKey {
        val keyBytes = decodeKeyBytes(encoded, X509_PEM_HEADER_LABEL)
        return try {
            KeyFactory.getInstance(ALGORITHM_ED25519).generatePublic(X509EncodedKeySpec(keyBytes))
        } catch (ex: InvalidKeySpecException) {
            throw IllegalArgumentException("Invalid Ed25519 X.509 public key", ex)
        }
    }

    /** Parses comma-separated `kid=base64X509` entries into an immutable public key map. */
    fun parseVerificationPublicKeys(raw: String): Map<String, PublicKey> {
        if (raw.isBlank()) return emptyMap()
        val entries = raw.split(',')
        val keys = mutableMapOf<String, PublicKey>()
        for (rawEntry in entries) {
            val entry = rawEntry.trim()
            require(entry.isNotBlank()) { "Verification public key entry must not be blank" }
            val separatorIndex = entry.indexOf('=')
            require(separatorIndex > 0) { "Invalid verificationPublicKeys entry; expected kid=base64X509" }
            val kid = entry.substring(0, separatorIndex).trim()
            val encodedKey = entry.substring(separatorIndex + 1).trim()
            require(kid.isNotBlank()) { "Verification key ID (kid) must not be blank" }
            require(encodedKey.isNotBlank()) { "Verification public key for '$kid' must not be blank" }
            require(kid !in keys) { "Duplicate verification key ID '$kid'" }
            keys[kid] = decodePublicKey(encodedKey)
        }
        return keys.toMap()
    }

    /** Signs a fixed probe with [privateKey] and verifies it with [publicKey] under Ed25519. */
    fun verifyKeyPairMatch(
        privateKey: PrivateKey,
        publicKey: PublicKey,
    ): Boolean =
        try {
            val signer = Signature.getInstance(ALGORITHM_ED25519)
            signer.initSign(privateKey)
            signer.update(KEY_PAIR_PROBE)
            val signature = signer.sign()

            val verifier = Signature.getInstance(ALGORITHM_ED25519)
            verifier.initVerify(publicKey)
            verifier.update(KEY_PAIR_PROBE)
            verifier.verify(signature)
        } catch (_: GeneralSecurityException) {
            false
        }
}

private fun decodeKeyBytes(
    encoded: String,
    pemLabel: String,
): ByteArray {
    val normalized =
        encoded
            .replace("\\r", "\r")
            .replace("\\n", "\n")
            .trim()
    require(normalized.isNotBlank()) { "Encoded Ed25519 $pemLabel must not be blank" }
    val base64Payload =
        if (PEM_BEGIN_PREFIX in normalized) {
            val beginMarker = "$PEM_BEGIN_PREFIX$pemLabel-----"
            val endMarker = "-----END $pemLabel-----"
            require(normalized.startsWith(beginMarker) && normalized.endsWith(endMarker)) {
                "Invalid PEM framing; expected $beginMarker ... $endMarker"
            }
            val body = normalized.removePrefix(beginMarker).removeSuffix(endMarker)
            require(PEM_BEGIN_PREFIX !in body) { "Unexpected multiple PEM blocks" }
            body.filter { !it.isWhitespace() }
        } else {
            normalized.filter { !it.isWhitespace() }
        }
    require(base64Payload.isNotBlank()) { "Encoded Ed25519 $pemLabel payload must not be blank" }
    return Base64.getDecoder().decode(base64Payload)
}
