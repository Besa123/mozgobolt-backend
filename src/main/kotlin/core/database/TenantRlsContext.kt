/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

private val RLS_SCOPE_PARAM_TYPE = VarCharColumnType(colLength = 16)
private val TENANT_PARAM_TYPE = VarCharColumnType(colLength = 32)
private const val SET_RLS_CONTEXT_SQL =
    "SELECT set_config('app.rls_scope', ?, true), set_config('app.current_company_id', ?, true)"

/** Explicit PostgreSQL Row-Level Security scope for the active transaction. */
sealed interface RlsScope {
    /** Restricts tenant-scoped tables to rows owned by [companyId]. */
    data class Company(
        /** Positive tenant company identifier. */
        val companyId: Long,
    ) : RlsScope {
        init {
            require(companyId > 0L) { "companyId must be positive" }
        }
    }

    /** Grants cross-company access for explicitly authorized system/viewer queries. */
    data object System : RlsScope
}

/**
 * Sets the transaction-local PostgreSQL RLS context (`app.rls_scope` and `app.current_company_id`).
 * Uses `is_local = true` so settings clear automatically at transaction end and remain safe under
 * PgBouncer transaction pooling.
 */
@Suppress("CommandInjection") // Exposed Transaction.exec executes parameterized SQL, not an OS shell command.
fun setRlsScopeInCurrentTransaction(scope: RlsScope) {
    val transaction = TransactionManager.currentOrNull() ?: return
    val (scopeName, companyIdText) =
        when (scope) {
            is RlsScope.Company -> "company" to scope.companyId.toString()
            RlsScope.System -> "system" to ""
        }
    transaction.exec(
        stmt = SET_RLS_CONTEXT_SQL,
        args =
            listOf(
                RLS_SCOPE_PARAM_TYPE to scopeName,
                TENANT_PARAM_TYPE to companyIdText,
            ),
        explicitStatementType = StatementType.SELECT,
    ) { resultSet ->
        resultSet.next()
    }
}

/** Sets the transaction-local tenant RLS scope to [RlsScope.Company] for [companyId]. */
fun setTenantCompanyIdInCurrentTransaction(companyId: Long) {
    setRlsScopeInCurrentTransaction(RlsScope.Company(companyId))
}

/** Sets the transaction-local RLS scope to [RlsScope.System] for explicit cross-company queries. */
fun setSystemRlsScopeInCurrentTransaction() {
    setRlsScopeInCurrentTransaction(RlsScope.System)
}

/** Clears `app.rls_scope` and `app.current_company_id` for the current transaction (fail-closed zero-row default). */
@Suppress("CommandInjection") // Exposed Transaction.exec executes a constant SQL literal, not an OS shell command.
fun clearTenantCompanyIdInCurrentTransaction() {
    val transaction = TransactionManager.currentOrNull() ?: return
    transaction.exec(
        stmt = SET_RLS_CONTEXT_SQL,
        args =
            listOf(
                RLS_SCOPE_PARAM_TYPE to "",
                TENANT_PARAM_TYPE to "",
            ),
        explicitStatementType = StatementType.SELECT,
    ) { resultSet ->
        resultSet.next()
    }
}
