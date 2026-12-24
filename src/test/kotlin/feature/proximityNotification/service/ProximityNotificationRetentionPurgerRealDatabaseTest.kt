/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.service

import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.proximityNotification.data.database.ProximityNotificationsTable
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityNotificationRepositoryI
import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationsTable
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaDuration

class ProximityNotificationRetentionPurgerRealDatabaseTest {
    @Test
    fun `invalid purger parameters are rejected`() {
        val scope = ApplicationBackgroundScope()
        try {
            assertFailsWith<IllegalArgumentException> {
                ProximityNotificationRetentionPurger(
                    repository = ProximityNotificationRepositoryI(),
                    tx = NoopTransactionalRunner(),
                    backgroundScope = scope,
                    retentionPeriod = Duration.ZERO,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                ProximityNotificationRetentionPurger(
                    repository = ProximityNotificationRepositoryI(),
                    tx = NoopTransactionalRunner(),
                    backgroundScope = scope,
                    batchSize = 0,
                )
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `chunked purge deletes over 1000 stale proximity_notifications while keeping recent rows`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val now = tx.transactional { repository.currentDatabaseTime() }
            val expiredAt =
                now.minus((DEFAULT_PROXIMITY_NOTIFICATION_RETENTION_DAYS + 1).days.toJavaDuration())
            val retainedAt =
                now.minus((DEFAULT_PROXIMITY_NOTIFICATION_RETENTION_DAYS - 1).days.toJavaDuration())

            tx.transactional {
                val company =
                    CompanyRepositoryI().create(
                        name = "Prox Purge Co",
                        inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                    )
                val vehicleRepo = VehicleRepositoryI()
                val vehicleIds =
                    (1..5).map { idx ->
                        checkNotNull(vehicleRepo.create(company.id, "Van $idx", "PRX-$idx")).id
                    }
                val savedLocationIds =
                    (1..231).map { idx ->
                        UserSavedLocationsTable.insertAndGetId { row ->
                            row[userId] = 1L
                            row[label] = "Loc $idx"
                            row[latitude] = BigDecimal("47.497900")
                            row[longitude] = BigDecimal("19.040200")
                            row[radiusKm] = BigDecimal("1.00")
                            row[createdAt] = now
                        }.value
                    }
                val expiredPairs =
                    savedLocationIds.take(230).flatMap { locId ->
                        vehicleIds.map { vehId -> Triple(locId, vehId, expiredAt) }
                    }
                val retainedPairs =
                    vehicleIds.map { vehId -> Triple(savedLocationIds.last(), vehId, retainedAt) }
                ProximityNotificationsTable.batchInsert(
                    data = expiredPairs + retainedPairs,
                    shouldReturnGeneratedValues = false,
                    useMultiRowValues = true,
                ) { (locId, vehId, timestamp) ->
                    this[ProximityNotificationsTable.buyerUserId] = 1L
                    this[ProximityNotificationsTable.savedLocationId] = locId
                    this[ProximityNotificationsTable.vehicleId] = vehId
                    this[ProximityNotificationsTable.lastAttemptedAt] = timestamp
                    this[ProximityNotificationsTable.currentlyInside] = false
                }
            }

            val scope = ApplicationBackgroundScope()
            val purger =
                ProximityNotificationRetentionPurger(
                    repository = repository,
                    tx = tx,
                    backgroundScope = scope,
                    batchSize = 500,
                )
            try {
                assertEquals(1_150, purger.purge())
                assertEquals(5L, tx.transactional { ProximityNotificationsTable.selectAll().count() })
            } finally {
                scope.cancel()
            }
        }
    }
}
