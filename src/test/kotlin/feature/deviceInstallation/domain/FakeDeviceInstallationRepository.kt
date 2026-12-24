/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import java.time.Instant

class FakeDeviceInstallationRepository : DeviceInstallationRepository {
    private val installationsById = mutableMapOf<Long, DeviceInstallation>()
    private var nextId = 1L

    fun seed(
        userId: Long,
        installationId: String,
        platform: DevicePlatform = DevicePlatform.ANDROID,
        updatedAt: Instant = Instant.now(),
    ): DeviceInstallation {
        val installation =
            DeviceInstallation(
                id = nextId++,
                userId = userId,
                installationId = installationId,
                platform = platform,
                createdAt = updatedAt,
                updatedAt = updatedAt,
                registrationVersion = 1L,
            )
        installationsById[installation.id] = installation
        return installation
    }

    override suspend fun register(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
        now: Instant,
    ): AppResult<DeviceInstallation, DeviceInstallationError> {
        val existing = installationsById.values.find { it.installationId == installationId }
        if (existing != null && existing.userId != userId) {
            return AppResult.Error(DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER)
        }
        val saved =
            existing?.copy(
                platform = platform,
                updatedAt = now,
                registrationVersion = existing.registrationVersion + 1L,
            ) ?: DeviceInstallation(
                id = nextId++,
                userId = userId,
                installationId = installationId,
                platform = platform,
                createdAt = now,
                updatedAt = now,
                registrationVersion = 1L,
            )
        installationsById[saved.id] = saved
        return AppResult.Success(saved)
    }

    override suspend fun findAllForUser(userId: Long): List<DeviceInstallation> =
        installationsById.values.filter { it.userId == userId }

    override suspend fun findLatestIdForUser(userId: Long): Long? =
        installationsById.values
            .asSequence()
            .filter { it.userId == userId }
            .maxOfOrNull(DeviceInstallation::id)

    override suspend fun findPageForUser(
        userId: Long,
        afterId: Long?,
        throughId: Long,
        limit: Int,
    ): List<DeviceInstallation> {
        require(limit > 0) { "Device installation page limit must be positive" }
        return installationsById.values
            .asSequence()
            .filter { it.userId == userId && it.id <= throughId && (afterId == null || it.id > afterId) }
            .sortedBy(DeviceInstallation::id)
            .take(limit)
            .toList()
    }

    override suspend fun deleteForUser(
        userId: Long,
        installationId: String,
    ): Boolean {
        val match =
            installationsById.values.find { it.userId == userId && it.installationId == installationId }
                ?: return false
        installationsById.remove(match.id)
        return true
    }

    override suspend fun deleteByIdForUser(
        userId: Long,
        id: Long,
    ): Boolean {
        val current = installationsById[id] ?: return false
        if (current.userId != userId) return false
        installationsById.remove(id)
        return true
    }

    override suspend fun deleteAllForUser(userId: Long): Int {
        val toRemove = installationsById.values.filter { it.userId == userId }.map(DeviceInstallation::id)
        toRemove.forEach(installationsById::remove)
        return toRemove.size
    }

    override suspend fun deleteIfCurrent(installation: DeviceInstallation): Boolean {
        val current = installationsById[installation.id] ?: return false
        if (current.userId != installation.userId) return false
        if (current.installationId != installation.installationId) return false
        if (current.registrationVersion != installation.registrationVersion) return false
        installationsById.remove(installation.id)
        return true
    }
}
