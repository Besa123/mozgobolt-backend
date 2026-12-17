/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.SignatureGenerationException
import com.auth0.jwt.exceptions.SignatureVerificationException
import com.auth0.jwt.interfaces.DecodedJWT
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

/**
 * Auth0 [Algorithm] backed by JVM JCA Ed25519 with `kid`-keyed lookup, optional JOSE `typ`
 * binding, and strict untrusted JOSE header rejection.
 */
class Ed25519JwtAlgorithm(
    private val signingPrivateKey: PrivateKey,
    verificationKeys: Map<String, PublicKey>,
    private val expectedJoseType: String? = null,
) : Algorithm(JWS_ALGORITHM_NAME, JCA_ALGORITHM_NAME) {
    private val verificationKeys: Map<String, PublicKey> = verificationKeys.toMap()

    init {
        require(expectedJoseType == null || expectedJoseType.isNotBlank()) {
            "expectedJoseType must not be blank"
        }
    }

    override fun sign(
        headerBytes: ByteArray,
        payloadBytes: ByteArray,
    ): ByteArray {
        val contentBytes = ByteArray(headerBytes.size + 1 + payloadBytes.size)
        headerBytes.copyInto(contentBytes, destinationOffset = 0)
        contentBytes[headerBytes.size] = '.'.code.toByte()
        payloadBytes.copyInto(contentBytes, destinationOffset = headerBytes.size + 1)
        return sign(contentBytes)
    }

    override fun sign(contentBytes: ByteArray): ByteArray =
        try {
            val signer = Signature.getInstance(JCA_ALGORITHM_NAME)
            signer.initSign(signingPrivateKey)
            signer.update(contentBytes)
            signer.sign()
        } catch (ex: GeneralSecurityException) {
            throw SignatureGenerationException(this, ex)
        }

    override fun verify(jwt: DecodedJWT) {
        val publicKey = resolveTrustedPublicKey(jwt) ?: throw SignatureVerificationException(this)
        if (!verifySignatureBytes(jwt, publicKey)) {
            throw SignatureVerificationException(this)
        }
    }

    private fun resolveTrustedPublicKey(jwt: DecodedJWT): PublicKey? {
        if (!hasTrustedJoseHeader(jwt)) return null
        val keyId: String = jwt.keyId?.takeIf(String::isNotBlank) ?: return null
        return verificationKeys[keyId]
    }

    private fun hasTrustedJoseHeader(jwt: DecodedJWT): Boolean {
        val hasValidAlgorithm = jwt.algorithm == JWS_ALGORITHM_NAME
        val hasValidType = expectedJoseType == null || jwt.type == expectedJoseType
        val hasForbiddenClaim = FORBIDDEN_HEADER_CLAIMS.any { name -> !jwt.getHeaderClaim(name).isMissing }
        return hasValidAlgorithm && hasValidType && !hasForbiddenClaim
    }

    private fun verifySignatureBytes(
        jwt: DecodedJWT,
        publicKey: PublicKey,
    ): Boolean {
        val header: String = jwt.header ?: return false
        val payload: String = jwt.payload ?: return false
        val signature: String = jwt.signature ?: return false
        if (header.isBlank() || payload.isBlank()) return false
        if (signature.isBlank()) return false
        if ('=' in signature) {
            return false
        }
        return try {
            val signatureBytes = Base64.getUrlDecoder().decode(signature)
            val signingInput = "$header.$payload".toByteArray(Charsets.UTF_8)
            val verifier = Signature.getInstance(JCA_ALGORITHM_NAME)
            verifier.initVerify(publicKey)
            verifier.update(signingInput)
            verifier.verify(signatureBytes)
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    companion object {
        const val JWS_ALGORITHM_NAME = "EdDSA"
        const val JCA_ALGORITHM_NAME = "Ed25519"
        private val FORBIDDEN_HEADER_CLAIMS = listOf("jwk", "jku", "x5u", "x5c", "crit")
    }
}
