/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.service

import com.mozgobolt.core.data.push.InvalidPushTargetException
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.push.PushNotificationSender
import com.mozgobolt.core.resilience.PUSH_MAX_CONCURRENT_CALLS
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationConstraints
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationDeliveryException
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.time.Instant

private val logger = KotlinLogging.logger {}

class DeviceInstallationServiceI(
    private val deviceInstallationRepository: DeviceInstallationRepository,
    private val tx: TransactionalRunner,
    private val pushNotificationSender: PushNotificationSender,
) : DeviceInstallationService {
    override suspend fun registerInstallation(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
    ): AppResult<DeviceInstallation, DeviceInstallationError> =
        tx.transactional {
            deviceInstallationRepository.lockUserScopeForUpdate(userId)
            val result =
                deviceInstallationRepository.register(
                    userId = userId,
                    installationId = installationId,
                    platform = platform,
                    now = Instant.now(),
                )
            if (result is AppResult.Success) {
                evictOverflowInstallations(userId = userId, keepInstallationId = result.data.id)
            }
            result
        }

    private suspend fun evictOverflowInstallations(
        userId: Long,
        keepInstallationId: Long,
    ) {
        val installations = deviceInstallationRepository.findAllForUser(userId)
        val overflowCount = installations.size - DeviceInstallationConstraints.MAX_INSTALLATIONS_PER_USER
        if (overflowCount <= 0) return

        val overflowIds =
            installations
                .filter { it.id != keepInstallationId }
                .sortedWith(compareBy<DeviceInstallation> { it.updatedAt }.thenBy { it.id })
                .take(overflowCount)
                .map(DeviceInstallation::id)
        if (overflowIds.isNotEmpty()) {
            deviceInstallationRepository.deleteByIdsForUser(userId, overflowIds)
        }
    }

    override suspend fun unregisterInstallation(
        userId: Long,
        installationId: String,
    ): AppResult<Unit, DeviceInstallationError> =
        tx.transactional {
            deviceInstallationRepository.deleteForUser(userId, installationId).toDeleteResult()
        }

    override suspend fun unregisterInstallationById(
        userId: Long,
        id: Long,
    ): AppResult<Unit, DeviceInstallationError> =
        tx.transactional {
            deviceInstallationRepository.deleteByIdForUser(userId, id).toDeleteResult()
        }

    private fun Boolean.toDeleteResult(): AppResult<Unit, DeviceInstallationError> =
        if (this) {
            AppResult.Success(Unit)
        } else {
            AppResult.Error(DeviceInstallationError.NOT_FOUND)
        }

    override suspend fun sendPush(
        userId: Long,
        data: Map<String, String>,
    ) {
        sendPush(userId, data, singleAttempt = false)
    }

    override suspend fun sendPushOnce(
        userId: Long,
        data: Map<String, String>,
    ) {
        sendPush(userId, data, singleAttempt = true)
    }

    private suspend fun sendPush(
        userId: Long,
        data: Map<String, String>,
        singleAttempt: Boolean,
    ) {
        var failedInstallationCount = 0
        installationPages(userId).collect { page ->
            failedInstallationCount += sendPage(page, data, singleAttempt)
        }
        if (failedInstallationCount > 0) {
            throw DeviceInstallationDeliveryException(failedInstallationCount)
        }
    }

    private fun installationPages(userId: Long): Flow<List<DeviceInstallation>> =
        flow {
            // Bound new rows, then close the transaction before push I/O; later pages can observe updates to old ids.
            val snapshot =
                tx.transactional {
                    deviceInstallationRepository.findLatestIdForUser(userId)?.let { throughId ->
                        throughId to
                            deviceInstallationRepository.findPageForUser(
                                userId = userId,
                                afterId = null,
                                throughId = throughId,
                                limit = PUSH_MAX_CONCURRENT_CALLS,
                            )
                    }
                } ?: return@flow
            val (throughId, firstPage) = snapshot
            if (firstPage.isEmpty()) return@flow

            var afterId = firstPage.last().id
            emit(firstPage)
            while (afterId < throughId) {
                val page =
                    tx.transactional {
                        deviceInstallationRepository.findPageForUser(
                            userId = userId,
                            afterId = afterId,
                            throughId = throughId,
                            limit = PUSH_MAX_CONCURRENT_CALLS,
                        )
                    }
                if (page.isEmpty()) return@flow
                afterId = page.last().id
                emit(page)
            }
        }

    private suspend fun sendPage(
        page: List<DeviceInstallation>,
        data: Map<String, String>,
        singleAttempt: Boolean,
    ): Int =
        coroutineScope {
            page
                .map { installation -> async { sendInstallation(installation, data, singleAttempt) } }
                .awaitAll()
                .count { it }
        }

    private suspend fun sendInstallation(
        installation: DeviceInstallation,
        data: Map<String, String>,
        singleAttempt: Boolean,
    ): Boolean =
        when (
            val result =
                runSuspendCatching {
                    if (singleAttempt) {
                        pushNotificationSender.sendOnce(installation.installationId, data)
                    } else {
                        pushNotificationSender.send(installation.installationId, data)
                    }
                }
        ) {
            is AppResult.Success -> {
                false
            }

            is AppResult.Error -> {
                if (result.errorType is InvalidPushTargetException) {
                    cleanupInvalidInstallation(installation)
                } else {
                    true
                }
            }
        }

    private suspend fun cleanupInvalidInstallation(installation: DeviceInstallation): Boolean =
        when (
            val result =
                runSuspendCatching {
                    tx.transactional {
                        deviceInstallationRepository.deleteIfCurrent(installation)
                    }
                }
        ) {
            is AppResult.Success -> {
                false
            }

            is AppResult.Error -> {
                logger.warn {
                    "Failed to clean up invalid push target for user ${installation.userId} " +
                        "(${result.errorType.javaClass.simpleName})"
                }
                true
            }
        }
}
