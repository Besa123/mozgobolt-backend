/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteService
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavoriteError
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import org.postgresql.util.PSQLException
import java.sql.SQLException

private const val FOREIGN_KEY_VIOLATION_SQL_STATE = "23503"
private const val COMPANY_FAVORITES_COMPANY_FK_CONSTRAINT = "fk_company_favorites_company_id__id"
internal const val MAX_FAVORITES_PER_USER = 100L

class CompanyFavoriteServiceI(
    private val favoriteRepository: CompanyFavoriteRepository,
    private val proximityNotificationRepository: ProximityNotificationRepository,
    private val companyRepository: CompanyRepository,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
) : CompanyFavoriteService {
    override suspend fun favoriteCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyFavoriteError> =
        try {
            tx.transactional {
                if (companyRepository.findById(companyId) == null) {
                    return@transactional AppResult.Error(CompanyFavoriteError.COMPANY_NOT_FOUND)
                }

                val currentCount = favoriteRepository.countForUserForUpdate(userId)
                // Re-favoriting an existing favorite stays idempotent even when the user is at cap,
                // checked after acquiring the per-user lock so concurrent duplicate requests serialize cleanly.
                when {
                    favoriteRepository.exists(userId, companyId) -> {
                        AppResult.Success(Unit)
                    }

                    currentCount >= MAX_FAVORITES_PER_USER -> {
                        AppResult.Error(CompanyFavoriteError.LIMIT_REACHED)
                    }

                    else -> {
                        if (favoriteRepository.addIfAbsent(userId, companyId) != null) {
                            // The company ID is the stable favorite key exposed to clients; the row ID is internal.
                            syncService.recordChange(
                                userId = userId,
                                entityType = SyncEntityType.COMPANY_FAVORITE,
                                entityId = companyId,
                                operation = SyncOperation.UPSERT,
                            )
                        }
                        AppResult.Success(Unit)
                    }
                }
            }
        } catch (failure: SQLException) {
            if (failure.isDeletedCompanyForeignKeyViolation()) {
                AppResult.Error(CompanyFavoriteError.COMPANY_NOT_FOUND)
            } else {
                throw failure
            }
        }

    override suspend fun unfavoriteCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyFavoriteError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            companyRepository.findById(companyId)
                ?: return@transactional AppResult.Error(CompanyFavoriteError.COMPANY_NOT_FOUND)

            val wasRemoved = favoriteRepository.remove(userId, companyId)
            if (wasRemoved) {
                proximityNotificationRepository.deleteForUserAndCompany(userId, companyId)
                syncService.recordChange(
                    userId = userId,
                    entityType = SyncEntityType.COMPANY_FAVORITE,
                    entityId = companyId,
                    operation = SyncOperation.DELETE,
                )
            }

            AppResult.Success(Unit)
        }

    override suspend fun listFavorites(
        userId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<CompanyFavorite> {
        val boundedLimit = maxPageSize.coerceIn(1, MAX_ALLOWED_PAGE_SIZE)
        return tx.transactional { favoriteRepository.findPageForUser(userId, boundedLimit, cursor) }
    }
}

private fun Throwable.isDeletedCompanyForeignKeyViolation(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<PSQLException>()
        .any {
            it.sqlState == FOREIGN_KEY_VIOLATION_SQL_STATE &&
                it.serverErrorMessage?.constraint == COMPANY_FAVORITES_COMPANY_FK_CONSTRAINT
        }
