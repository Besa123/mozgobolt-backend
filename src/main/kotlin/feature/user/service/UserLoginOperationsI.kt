/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.isLockedAt
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID

private val logger = KotlinLogging.logger {}

private data class ReservedLoginAttempt(
    val userId: Long,
    val passwordHash: String,
    val reservedAttempts: Int,
    val reservedLockedUntil: Instant?,
)

private sealed interface LoginReservation {
    data class Reserved(
        val attempt: ReservedLoginAttempt,
    ) : LoginReservation

    data object MissingUser : LoginReservation

    data class AlreadyLocked(
        val userId: Long,
    ) : LoginReservation
}

internal class UserLoginOperationsI(
    private val userRepository: UserRepository,
    private val passwordService: PasswordService,
    private val tokenManager: TokenManager,
    private val emailValidator: EmailValidator,
    private val tx: TransactionalRunner,
) {
    private val dummyPasswordHashMutex = Mutex()

    @Volatile
    private var cachedDummyPasswordHash: String? = null

    suspend fun warmUpDummyPasswordHash() {
        dummyPasswordHash()
    }

    suspend fun signInUser(
        password: String,
        email: String,
    ): AppResult<AuthResponse, LoginError> {
        val normalizedEmail = emailValidator.normalize(email)
        return when (val reservation = reserveLoginAttempt(normalizedEmail)) {
            LoginReservation.MissingUser -> {
                verifyDummyPassword(password)
                AppResult.Error(LoginError.INVALID_CREDENTIALS)
            }

            is LoginReservation.AlreadyLocked -> {
                verifyDummyPassword(password)
                logger.warn { "Login attempt on locked account: ${reservation.userId}" }
                AppResult.Error(LoginError.ACCOUNT_LOCKED)
            }

            is LoginReservation.Reserved -> {
                verifyReservedAttempt(password, reservation.attempt)
            }
        }
    }

    private suspend fun reserveLoginAttempt(normalizedEmail: String): LoginReservation =
        tx.transactional {
            val user =
                userRepository.findUserByEmailForUpdate(normalizedEmail)
                    ?: return@transactional LoginReservation.MissingUser
            val databaseNow = userRepository.currentDatabaseTime()
            if (user.isLockedAt(databaseNow)) {
                return@transactional LoginReservation.AlreadyLocked(user.id)
            }

            val nextAttempts = user.failedLoginAttempts + 1
            val nextLockedUntil = LockoutPolicy.calculateLockUntil(nextAttempts, databaseNow)
            userRepository.updateLoginFailureState(
                userId = user.id,
                failedAttempts = nextAttempts,
                lockedUntil = nextLockedUntil,
            )
            LoginReservation.Reserved(
                ReservedLoginAttempt(
                    userId = user.id,
                    passwordHash = user.passwordHash,
                    reservedAttempts = nextAttempts,
                    reservedLockedUntil = nextLockedUntil,
                ),
            )
        }

    private suspend fun verifyReservedAttempt(
        password: String,
        reserved: ReservedLoginAttempt,
    ): AppResult<AuthResponse, LoginError> {
        if (passwordService.verifyPassword(password = password, hash = reserved.passwordHash)) {
            return completeSuccessfulSignIn(reserved)
        }

        if (reserved.reservedLockedUntil != null) {
            logger.warn {
                "Account ${reserved.userId} locked until ${reserved.reservedLockedUntil} " +
                    "after ${reserved.reservedAttempts} failed attempts"
            }
            return AppResult.Error(LoginError.ACCOUNT_LOCKED)
        }

        return AppResult.Error(LoginError.INVALID_CREDENTIALS)
    }

    private suspend fun verifyDummyPassword(password: String) {
        passwordService.verifyPassword(password = password, hash = dummyPasswordHash())
    }

    private suspend fun dummyPasswordHash(): String {
        cachedDummyPasswordHash?.let { return it }
        return dummyPasswordHashMutex.withLock {
            cachedDummyPasswordHash
                ?: passwordService
                    .hashPassword(UUID.randomUUID().toString())
                    .also { cachedDummyPasswordHash = it }
        }
    }

    private suspend fun completeSuccessfulSignIn(reserved: ReservedLoginAttempt): AppResult<AuthResponse, LoginError> =
        tx.transactional {
            val currentUser =
                userRepository.findUserByIdForUpdate(reserved.userId)
                    ?: return@transactional AppResult.Error(LoginError.INVALID_CREDENTIALS)
            val databaseNow = userRepository.currentDatabaseTime()
            if (currentUser.passwordHash != reserved.passwordHash) {
                return@transactional AppResult.Error(LoginError.INVALID_CREDENTIALS)
            }
            val isLockedConcurrently =
                currentUser.isLockedAt(databaseNow) && currentUser.lockedUntil != reserved.reservedLockedUntil
            if (isLockedConcurrently) {
                logger.warn { "Login attempt on locked account: ${currentUser.id}" }
                return@transactional AppResult.Error(LoginError.ACCOUNT_LOCKED)
            }

            if (currentUser.failedLoginAttempts > 0 || currentUser.lockedUntil != null) {
                userRepository.resetFailedLogins(currentUser.id)
            }

            issueSessionTokens(currentUser, databaseNow)
        }

    private suspend fun issueSessionTokens(
        currentUser: User,
        issuedAt: Instant,
    ): AppResult.Success<AuthResponse> {
        val familyId = UUID.randomUUID().toString()
        val refreshToken =
            tokenManager.generateRefreshToken(
                userId = currentUser.id,
                issuedAt = issuedAt,
            )
        userRepository.saveRefreshToken(
            userId = currentUser.id,
            token = tokenManager.hashTokenForStorage(refreshToken.token),
            familyId = familyId,
            tokenExpiresAt = refreshToken.expiresAt,
            familyExpiresAt = refreshToken.expiresAt,
        )
        val accessToken =
            tokenManager.generateAccessToken(
                userId = currentUser.id,
                role = currentUser.role.name,
                familyId = familyId,
                issuedAt = issuedAt,
            )
        return AppResult.Success(AuthResponse(accessToken = accessToken, refreshToken = refreshToken.token))
    }
}
