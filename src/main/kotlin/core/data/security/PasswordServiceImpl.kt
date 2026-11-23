/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.security.PasswordService
import com.password4j.Argon2Function
import com.password4j.Password
import com.password4j.types.Argon2
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val logger = KotlinLogging.logger {}

class PasswordServiceImpl(
    private val pepper: String,
    private val hashingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : PasswordService {
    init {
        require(pepper.isNotBlank()) { "Password pepper must not be blank" }
    }

    private val argon2 =
        Argon2Function.getInstance(
            ARGON2_MEMORY_KB,
            ARGON2_ITERATIONS,
            ARGON2_PARALLELISM,
            ARGON2_LENGTH,
            Argon2.ID,
        )

    override suspend fun hashPassword(password: String): String {
        val normalized = PasswordPolicy.normalize(password)
        require(normalized.length <= PasswordPolicy.MAX_LENGTH) { "Password too long" }

        return withContext(hashingDispatcher) {
            Password
                .hash(normalized)
                .addRandomSalt()
                .addPepper(pepper)
                .with(argon2)
                .result
        }
    }

    @Suppress("TooGenericExceptionCaught") // Password4j reports malformed hashes through multiple runtime exceptions.
    override suspend fun verifyPassword(
        password: String,
        hash: String,
    ): Boolean {
        val normalized = PasswordPolicy.normalize(password)
        if (normalized.length > PasswordPolicy.MAX_LENGTH) return false

        return withContext(hashingDispatcher) {
            try {
                val hashFunction = Argon2Function.getInstanceFromHash(hash)
                Password
                    .check(normalized, hash)
                    .addPepper(pepper)
                    .with(hashFunction)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                logger.warn {
                    "Password hash could not be parsed during verification " +
                        "(${failure.javaClass.simpleName})"
                }
                false
            }
        }
    }

    companion object {
        private const val ARGON2_MEMORY_KB = 65_536
        private const val ARGON2_ITERATIONS = 3
        private const val ARGON2_PARALLELISM = 1
        private const val ARGON2_LENGTH = 64
    }
}
