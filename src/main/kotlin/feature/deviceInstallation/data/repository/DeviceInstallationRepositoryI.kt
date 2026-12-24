/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.data.repository

import com.mozgobolt.feature.deviceInstallation.data.database.DeviceInstallationsTable
import com.mozgobolt.feature.deviceInstallation.data.mapper.toDeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.upsert
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
private const val INSTALLATION_HASH_DOMAIN = "mozgo-device-installation-v1:"
private val DEVICE_INSTALLATION_COLUMNS =
    listOf(
        DeviceInstallationsTable.id,
        DeviceInstallationsTable.userId,
        DeviceInstallationsTable.installationId,
        DeviceInstallationsTable.platform,
        DeviceInstallationsTable.createdAt,
        DeviceInstallationsTable.updatedAt,
        DeviceInstallationsTable.registrationVersion,
    )

class DeviceInstallationRepositoryI(
    installationHashKey: String,
) : DeviceInstallationRepository {
    private val installationHashKeySpec: SecretKeySpec

    init {
        require(installationHashKey.isNotBlank()) { "Device installation hash key must not be blank" }
        installationHashKeySpec =
            SecretKeySpec(installationHashKey.toByteArray(StandardCharsets.UTF_8), HMAC_SHA256_ALGORITHM)
    }

    override suspend fun register(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
        now: Instant,
    ): DeviceInstallation {
        val installationIdHash = hashInstallationId(installationId)
        DeviceInstallationsTable.upsert(
            DeviceInstallationsTable.installationIdHash,
            onUpdate = { update ->
                update[DeviceInstallationsTable.installationId] = installationId
                update[DeviceInstallationsTable.platform] = platform
                update[DeviceInstallationsTable.userId] = userId
                update[DeviceInstallationsTable.updatedAt] = now
                update[DeviceInstallationsTable.registrationVersion] =
                    DeviceInstallationsTable.registrationVersion + 1L
            },
        ) {
            it[DeviceInstallationsTable.userId] = userId
            it[DeviceInstallationsTable.installationId] = installationId
            it[DeviceInstallationsTable.installationIdHash] = installationIdHash
            it[DeviceInstallationsTable.platform] = platform
            it[DeviceInstallationsTable.createdAt] = now
            it[DeviceInstallationsTable.updatedAt] = now
            it[DeviceInstallationsTable.registrationVersion] = 1L
        }

        val registered =
            DeviceInstallationsTable
                .select(DEVICE_INSTALLATION_COLUMNS)
                .where { DeviceInstallationsTable.installationIdHash eq installationIdHash }
                .single()
                .toDeviceInstallation()
        check(registered.installationId == installationId) { "Installation ID hash collision" }
        return registered
    }

    override suspend fun findAllForUser(userId: Long): List<DeviceInstallation> =
        DeviceInstallationsTable
            .select(DEVICE_INSTALLATION_COLUMNS)
            .where { DeviceInstallationsTable.userId eq userId }
            .orderBy(DeviceInstallationsTable.id to SortOrder.ASC)
            .map { it.toDeviceInstallation() }

    override suspend fun findLatestIdForUser(userId: Long): Long? =
        DeviceInstallationsTable
            .select(DeviceInstallationsTable.id)
            .where { DeviceInstallationsTable.userId eq userId }
            .orderBy(DeviceInstallationsTable.id to SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.let { row -> row[DeviceInstallationsTable.id].value }

    override suspend fun findPageForUser(
        userId: Long,
        afterId: Long?,
        throughId: Long,
        limit: Int,
    ): List<DeviceInstallation> {
        require(limit > 0) { "Device installation page limit must be positive" }

        val query =
            DeviceInstallationsTable
                .select(DEVICE_INSTALLATION_COLUMNS)
                .where {
                    (DeviceInstallationsTable.userId eq userId) and
                        (DeviceInstallationsTable.id lessEq throughId)
                }
        afterId?.let { cursor ->
            query.andWhere { DeviceInstallationsTable.id greater cursor }
        }

        return query
            .orderBy(DeviceInstallationsTable.id to SortOrder.ASC)
            .limit(limit)
            .map { it.toDeviceInstallation() }
    }

    override suspend fun deleteForUser(
        userId: Long,
        installationId: String,
    ): Boolean {
        val installationIdHash = hashInstallationId(installationId)
        return DeviceInstallationsTable.deleteWhere {
            (DeviceInstallationsTable.userId eq userId) and
                (DeviceInstallationsTable.installationIdHash eq installationIdHash) and
                (DeviceInstallationsTable.installationId eq installationId)
        } > 0
    }

    override suspend fun deleteByIdForUser(
        userId: Long,
        id: Long,
    ): Boolean =
        DeviceInstallationsTable.deleteWhere {
            (DeviceInstallationsTable.id eq id) and (DeviceInstallationsTable.userId eq userId)
        } > 0

    override suspend fun deleteAllForUser(userId: Long): Int =
        DeviceInstallationsTable.deleteWhere { DeviceInstallationsTable.userId eq userId }

    override suspend fun deleteIfCurrent(installation: DeviceInstallation): Boolean {
        val installationIdHash = hashInstallationId(installation.installationId)
        return DeviceInstallationsTable.deleteWhere {
            (DeviceInstallationsTable.userId eq installation.userId) and
                (DeviceInstallationsTable.installationIdHash eq installationIdHash) and
                (DeviceInstallationsTable.installationId eq installation.installationId) and
                (DeviceInstallationsTable.registrationVersion eq installation.registrationVersion)
        } > 0
    }

    private fun hashInstallationId(installationId: String): String {
        val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
        mac.init(installationHashKeySpec)
        val message = "$INSTALLATION_HASH_DOMAIN$installationId".toByteArray(StandardCharsets.UTF_8)
        return HexFormat.of().formatHex(mac.doFinal(message))
    }
}
