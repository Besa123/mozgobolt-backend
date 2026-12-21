/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import java.sql.SQLException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VehiclesRlsPilotRealDatabaseTest {
    @Test
    fun `vehicles RLS pilot isolates tenants under a NOBYPASSRLS role and fails closed when unset`() =
        runBlocking {
            skipIfNoDocker()
            withRealDatabase { db, _ ->
                val (companyA, companyB) = seedCompaniesAndVehicles(db)
                val appRole = "rls_pilot_${UUID.randomUUID().toString().replace("-", "").take(12)}"
                enableVehiclesRlsForRole(db, appRole)

                // Unset tenant context fails closed to zero rows.
                val unsetCount = countVehiclesAsRole(db, appRole, companyId = null)
                assertEquals(0, unsetCount)

                // Company A sees only its own vehicle.
                assertEquals(1, countVehiclesAsRole(db, appRole, companyA))
                assertEquals(1, countVehiclesAsRole(db, appRole, companyB))

                // Cross-company UPDATE affects 0 rows and leaves Company B row intact.
                val updatedRows =
                    suspendTransaction(db = db) {
                        execAsRole(appRole)
                        setTenantCompanyIdInCurrentTransaction(companyA)
                        TransactionManager.current().exec(
                            stmt = "UPDATE vehicles SET label = 'Tampered' WHERE company_id = $companyB",
                            explicitStatementType = StatementType.UPDATE,
                        )
                        TransactionManager.current().exec(
                            stmt = "SELECT count(*) FROM vehicles WHERE label = 'Tampered'",
                            explicitStatementType = StatementType.SELECT,
                        ) { rs -> if (rs.next()) rs.getInt(1) else -1 }
                    }
                assertEquals(0, updatedRows)

                // Cross-company INSERT is rejected with SQLSTATE 42501.
                val insertError =
                    assertFailsWith<ExposedSQLException> {
                        suspendTransaction(db = db) {
                            execAsRole(appRole)
                            setTenantCompanyIdInCurrentTransaction(companyA)
                            TransactionManager.current().exec(
                                stmt =
                                    """
                                    INSERT INTO vehicles (company_id, created_at, label, license_plate)
                                    VALUES ($companyB, now(), 'Evil', 'EVIL-1')
                                    """.trimIndent(),
                                explicitStatementType = StatementType.INSERT,
                            )
                        }
                    }
                assertEquals("42501", (insertError.cause as? SQLException)?.sqlState)

                // EXPLAIN (ANALYZE, BUFFERS) executes cleanly with RLS active.
                val planLines =
                    suspendTransaction(db = db) {
                        execAsRole(appRole)
                        setTenantCompanyIdInCurrentTransaction(companyA)
                        TransactionManager.current().exec(
                            stmt = "EXPLAIN (ANALYZE, BUFFERS) SELECT id FROM vehicles WHERE archived_at IS NULL",
                            explicitStatementType = StatementType.SELECT,
                        ) { rs ->
                            buildList {
                                while (rs.next()) add(rs.getString(1))
                            }
                        } ?: emptyList()
                    }
                assertTrue(planLines.isNotEmpty(), "Expected EXPLAIN (ANALYZE, BUFFERS) output")
            }
        }

    private suspend fun seedCompaniesAndVehicles(db: org.jetbrains.exposed.v1.jdbc.Database): Pair<Long, Long> =
        suspendTransaction(db = db) {
            val companyA = insertCompany("Alpha Co", "ALPHA001")
            val companyB = insertCompany("Beta Co", "BETA0001")
            insertVehicle(companyA, "Truck A", "AAA-111")
            insertVehicle(companyB, "Truck B", "BBB-222")
            companyA to companyB
        }

    private fun insertCompany(
        name: String,
        inviteCode: String,
    ): Long =
        checkNotNull(
            TransactionManager.current().exec(
                stmt =
                    """
                    INSERT INTO companies (created_at, name, invite_code)
                    VALUES (now(), '$name', '$inviteCode')
                    RETURNING id
                    """.trimIndent(),
                explicitStatementType = StatementType.SELECT,
            ) { rs -> if (rs.next()) rs.getLong(1) else null },
        )

    private fun insertVehicle(
        companyId: Long,
        label: String,
        plate: String,
    ) {
        TransactionManager.current().exec(
            stmt =
                """
                INSERT INTO vehicles (company_id, created_at, label, license_plate)
                VALUES ($companyId, now(), '$label', '$plate')
                """.trimIndent(),
            explicitStatementType = StatementType.INSERT,
        )
    }

    private suspend fun enableVehiclesRlsForRole(
        db: org.jetbrains.exposed.v1.jdbc.Database,
        roleName: String,
    ) {
        suspendTransaction(db = db) {
            val statements =
                listOf(
                    "CREATE ROLE $roleName NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS",
                    "GRANT USAGE ON SCHEMA public TO $roleName",
                    "GRANT SELECT, INSERT, UPDATE, DELETE ON vehicles TO $roleName",
                    "GRANT USAGE, SELECT ON SEQUENCE vehicles_id_seq TO $roleName",
                    "ALTER TABLE vehicles ENABLE ROW LEVEL SECURITY",
                    "ALTER TABLE vehicles FORCE ROW LEVEL SECURITY",
                    """
                    CREATE POLICY vehicles_company_isolation ON vehicles
                        USING (company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT)
                        WITH CHECK (company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT)
                    """.trimIndent(),
                )
            statements.forEach { sql ->
                TransactionManager.current().exec(sql)
            }
        }
    }

    private suspend fun countVehiclesAsRole(
        db: org.jetbrains.exposed.v1.jdbc.Database,
        roleName: String,
        companyId: Long?,
    ): Int =
        suspendTransaction(db = db) {
            execAsRole(roleName)
            if (companyId != null) {
                setTenantCompanyIdInCurrentTransaction(companyId)
            } else {
                clearTenantCompanyIdInCurrentTransaction()
            }
            checkNotNull(
                TransactionManager.current().exec(
                    stmt = "SELECT count(*) FROM vehicles",
                    explicitStatementType = StatementType.SELECT,
                ) { rs -> if (rs.next()) rs.getInt(1) else null },
            )
        }

    private fun execAsRole(roleName: String) {
        TransactionManager.current().exec("SET LOCAL ROLE $roleName")
    }
}
