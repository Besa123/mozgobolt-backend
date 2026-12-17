/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.user.domain.UserRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration
import kotlin.time.Duration as KotlinDuration

private val logger = KotlinLogging.logger {}
private const val SESSION_REVOCATION_CHANNEL = "mozgobolt:session-revocations:v1"

sealed interface SessionRevocationEvent {
    /** A revocation affecting every session of [userId]. */
    data class UserRevoked(
        /** The user whose sessions were revoked. */
        val userId: Long,
    ) : SessionRevocationEvent

    /** A revocation affecting one refresh-token family of [userId]. */
    data class FamilyRevoked(
        /** The user whose sessions were revoked. */
        val userId: Long,
        /** The refresh-token family that was revoked. */
        val familyId: String,
    ) : SessionRevocationEvent
}

class SessionRevocationBus(
    private val messageRelay: MessageRelay? = null,
) {
    private val events = MutableSharedFlow<SessionRevocationEvent>(extraBufferCapacity = 256)
    private var relayJob: Job? = null

    suspend fun notifyFamilyRevoked(
        userId: Long,
        familyId: String,
    ) {
        events.tryEmit(SessionRevocationEvent.FamilyRevoked(userId, familyId))
        publishRemote("F:$userId:$familyId")
    }

    suspend fun notifyUserRevoked(userId: Long) {
        events.tryEmit(SessionRevocationEvent.UserRevoked(userId))
        publishRemote("U:$userId")
    }

    @Synchronized
    fun startRelay(backgroundScope: ApplicationBackgroundScope) {
        val relay = messageRelay ?: return
        if (!relay.isCrossInstanceRelaySupported || relayJob?.isActive == true) return
        relayJob =
            backgroundScope.launch(CoroutineName("session-revocation-relay")) {
                relay.subscribe(SESSION_REVOCATION_CHANNEL).collect { payload ->
                    parsePayload(payload)?.let(events::tryEmit)
                }
            }
    }

    fun eventsFor(
        userId: Long,
        familyId: String,
    ): Flow<Unit> =
        events
            .filter { event ->
                when (event) {
                    is SessionRevocationEvent.UserRevoked -> event.userId == userId
                    is SessionRevocationEvent.FamilyRevoked -> event.userId == userId && event.familyId == familyId
                }
            }
            .map {}

    private suspend fun publishRemote(payload: String) {
        val relay = messageRelay ?: return
        if (!relay.isCrossInstanceRelaySupported) return
        runSuspendCatching { relay.publish(SESSION_REVOCATION_CHANNEL, payload) }
            .onError { failure ->
                logger.warn(failure) { "Failed to broadcast session revocation over message relay" }
            }
    }

    private fun parsePayload(payload: String): SessionRevocationEvent? =
        when {
            payload.startsWith("U:") -> {
                payload.removePrefix("U:").toLongOrNull()?.let(SessionRevocationEvent::UserRevoked)
            }

            payload.startsWith("F:") -> {
                val parts = payload.removePrefix("F:").split(":", limit = 2)
                val userId = parts.getOrNull(0)?.toLongOrNull()
                val familyId = parts.getOrNull(1)?.takeIf(String::isNotBlank)
                if (userId != null && familyId != null) {
                    SessionRevocationEvent.FamilyRevoked(userId, familyId)
                } else {
                    null
                }
            }

            else -> {
                null
            }
        }
}

class AccessTokenSessionValidatorI(
    private val userRepository: UserRepository,
    private val tx: TransactionalRunner,
    private val revocationBus: SessionRevocationBus? = null,
) : AccessTokenSessionValidator {
    override suspend fun remainingValidity(
        userId: Long,
        familyId: String,
        expiresAt: Instant,
    ): KotlinDuration? =
        tx.transactional {
            val databaseNow = userRepository.currentDatabaseTime()
            if (!expiresAt.isAfter(databaseNow)) return@transactional null
            val familyExpiresAt =
                userRepository.activeTokenFamilyExpiresAt(userId, familyId, databaseNow)
                    ?: return@transactional null

            Duration.between(databaseNow, minOf(expiresAt, familyExpiresAt)).toKotlinDuration()
        }

    override fun revocationEventsFor(
        userId: Long,
        familyId: String,
    ): Flow<Unit> = revocationBus?.eventsFor(userId, familyId) ?: super.revocationEventsFor(userId, familyId)
}
