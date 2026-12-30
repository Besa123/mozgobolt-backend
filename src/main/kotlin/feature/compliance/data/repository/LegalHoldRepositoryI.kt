/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.feature.compliance.data.database.ErasureTombstoneLedgerTable
import com.mozgobolt.feature.compliance.data.database.LegalHoldRecordsTable
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.ErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Instant

private const val ERASURE_SUBJECT_DOMAIN = "erasure-user:"

class LegalHoldRepositoryI(
    private val tokenManager: TokenManager,
    private val tx: TransactionalRunner,
) : LegalHoldChecker,
    ErasureTombstoneRecorder {
    override suspend fun hasActiveHoldForUser(userId: Long): Boolean =
        hasActiveHoldForColumn(LegalHoldRecordsTable.subjectUserId, userId)

    override suspend fun hasActiveHoldForCompany(companyId: Long): Boolean =
        hasActiveHoldForColumn(LegalHoldRecordsTable.companyId, companyId)

    override suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean =
        hasActiveHoldForColumn(LegalHoldRecordsTable.vehicleId, vehicleId)

    override suspend fun findActiveHeldUserIds(): Set<Long> = findActiveHeldIds(LegalHoldRecordsTable.subjectUserId)

    override suspend fun findActiveHeldCompanyIds(): Set<Long> = findActiveHeldIds(LegalHoldRecordsTable.companyId)

    override suspend fun findActiveHeldVehicleIds(): Set<Long> = findActiveHeldIds(LegalHoldRecordsTable.vehicleId)

    override suspend fun findActiveHoldScope(): ScopedLegalHolds =
        inTransaction {
            val now = PostgresDatabaseClock.now()
            val userIds = mutableSetOf<Long>()
            val companyIds = mutableSetOf<Long>()
            val vehicleIds = mutableSetOf<Long>()
            LegalHoldRecordsTable
                .select(
                    LegalHoldRecordsTable.subjectUserId,
                    LegalHoldRecordsTable.companyId,
                    LegalHoldRecordsTable.vehicleId,
                ).where { activeHoldCondition(now) }
                .forEach { row ->
                    row[LegalHoldRecordsTable.subjectUserId]?.let(userIds::add)
                    row[LegalHoldRecordsTable.companyId]?.let(companyIds::add)
                    row[LegalHoldRecordsTable.vehicleId]?.let(vehicleIds::add)
                }
            ScopedLegalHolds(
                userIds = userIds,
                companyIds = companyIds,
                vehicleIds = vehicleIds,
            )
        }

    override suspend fun hasAnyActiveHold(): Boolean =
        inTransaction {
            val now = PostgresDatabaseClock.now()
            !LegalHoldRecordsTable
                .select(LegalHoldRecordsTable.id)
                .where { activeHoldCondition(now) }
                .limit(1)
                .empty()
        }

    override suspend fun hasGlobalActiveHold(): Boolean =
        inTransaction {
            val now = PostgresDatabaseClock.now()
            !LegalHoldRecordsTable
                .select(LegalHoldRecordsTable.id)
                .where { activeHoldCondition(now) and globalHoldCondition() }
                .limit(1)
                .empty()
        }

    override suspend fun findActiveHoldState(): ActiveLegalHoldState =
        inTransaction {
            val now = PostgresDatabaseClock.now()
            val userIds = mutableSetOf<Long>()
            val companyIds = mutableSetOf<Long>()
            val vehicleIds = mutableSetOf<Long>()
            val rows =
                LegalHoldRecordsTable
                    .select(
                        LegalHoldRecordsTable.subjectUserId,
                        LegalHoldRecordsTable.companyId,
                        LegalHoldRecordsTable.vehicleId,
                    ).where { activeHoldCondition(now) }
            var hasGlobalHold = false
            for (row in rows) {
                val subjectUserId = row[LegalHoldRecordsTable.subjectUserId]
                val companyId = row[LegalHoldRecordsTable.companyId]
                val vehicleId = row[LegalHoldRecordsTable.vehicleId]
                val hasAnyScope = (subjectUserId ?: companyId ?: vehicleId) != null
                if (!hasAnyScope) {
                    hasGlobalHold = true
                    break
                }
                subjectUserId?.let(userIds::add)
                companyId?.let(companyIds::add)
                vehicleId?.let(vehicleIds::add)
            }
            if (hasGlobalHold) {
                ActiveLegalHoldState.Global
            } else {
                ActiveLegalHoldState.Scoped(
                    ScopedLegalHolds(
                        userIds = userIds.toSet(),
                        companyIds = companyIds.toSet(),
                        vehicleIds = vehicleIds.toSet(),
                    ),
                )
            }
        }

    private suspend fun hasActiveHoldForColumn(
        column: Column<Long?>,
        targetId: Long,
    ): Boolean =
        inTransaction {
            val now = PostgresDatabaseClock.now()
            !LegalHoldRecordsTable
                .select(LegalHoldRecordsTable.id)
                .where { activeHoldCondition(now) and ((column eq targetId) or globalHoldCondition()) }
                .limit(1)
                .empty()
        }

    private fun globalHoldCondition(): Op<Boolean> =
        LegalHoldRecordsTable.subjectUserId.isNull() and
            LegalHoldRecordsTable.companyId.isNull() and
            LegalHoldRecordsTable.vehicleId.isNull()

    private suspend fun findActiveHeldIds(column: Column<Long?>): Set<Long> =
        inTransaction {
            val now = PostgresDatabaseClock.now()
            LegalHoldRecordsTable
                .select(column)
                .where { activeHoldCondition(now) and column.isNotNull() }
                .mapNotNullTo(HashSet()) { row -> row[column] }
        }

    override suspend fun recordUserErasure(
        userId: Long,
        erasedAt: Instant,
    ) {
        inTransaction {
            val subjectHmacId = tokenManager.hashTokenForStorage("$ERASURE_SUBJECT_DOMAIN$userId")
            ErasureTombstoneLedgerTable.insert { row ->
                row[ErasureTombstoneLedgerTable.subjectHmacId] = subjectHmacId
                row[ErasureTombstoneLedgerTable.erasedAt] = erasedAt
            }
        }
    }

    private fun activeHoldCondition(now: Instant): Op<Boolean> =
        LegalHoldRecordsTable.releasedAt.isNull() and
            (LegalHoldRecordsTable.holdExpiresAt.isNull() or (LegalHoldRecordsTable.holdExpiresAt greater now))

    private suspend fun <T> inTransaction(block: suspend () -> T): T =
        if (TransactionManager.currentOrNull() != null) {
            block()
        } else {
            tx.transactional(block)
        }
}
