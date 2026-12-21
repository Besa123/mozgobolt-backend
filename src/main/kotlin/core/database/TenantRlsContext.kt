/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

private val TENANT_PARAM_TYPE = VarCharColumnType(colLength = 32)

/**
 * Sets the transaction-local PostgreSQL tenant GUC (`app.current_company_id`) for RLS policies.
 * Uses `is_local = true` so the setting is automatically cleared at transaction end and remains
 * safe under PgBouncer transaction pooling.
 */
@Suppress("CommandInjection") // Exposed Transaction.exec executes parameterized SQL, not an OS shell command.
fun setTenantCompanyIdInCurrentTransaction(companyId: Long) {
    require(companyId > 0L) { "companyId must be positive" }
    TransactionManager.current().exec(
        stmt = "SELECT set_config('app.current_company_id', ?, true)",
        args = listOf(TENANT_PARAM_TYPE to companyId.toString()),
        explicitStatementType = StatementType.SELECT,
    )
}

/** Clears `app.current_company_id` for the current transaction (fail-closed zero-row default). */
@Suppress("CommandInjection") // Exposed Transaction.exec executes a constant SQL literal, not an OS shell command.
fun clearTenantCompanyIdInCurrentTransaction() {
    TransactionManager.current().exec(
        stmt = "SELECT set_config('app.current_company_id', '', true)",
        explicitStatementType = StatementType.SELECT,
    )
}
