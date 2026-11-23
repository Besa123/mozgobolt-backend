/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.assertInstantMatchesPostgresPrecision
import com.mozgobolt.core.captureExecutedSql
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.core.withRealDatabaseDataSource
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.postgresql.PGStatement
import org.postgresql.util.PSQLException
import java.security.SecureRandom
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HASH_BYTE_LENGTH = 32
private const val SQLSTATE_CHECK_VIOLATION = "23514"
private const val ACTIVE_TOKEN_EXPIRY_SECONDS = 3_600L
private const val ACTIVE_FAMILY_EXPIRY_SECONDS = 7_200L
private const val EXPIRED_TOKEN_SECONDS = 60L
private const val BOUNDARY_EXPIRY_SECONDS = 3_600L
private const val DECOY_REVOKED_TOKEN_COUNT = 12
private const val GENERIC_PLAN_EXECUTION_COUNT = 7
private const val PARAM_USER_ID = 1
private const val PARAM_FAMILY_ID = 2
private const val PARAM_EXPIRES_AT = 3
private const val PARAM_FAMILY_EXPIRES_AT = 4
private val PREPARED_NAME_REGEX = Regex("^[A-Za-z0-9_]+$")
private val ACTIVE_TOKEN_FAMILY_EXPIRY_SQL =
    """
        SELECT family_expires_at
        FROM refresh_tokens
        WHERE user_id = ?
          AND family_id = ?
          AND is_revoked = FALSE
          AND expires_at > ?
          AND family_expires_at > ?
        LIMIT 1
    """.trimIndent()

private data class ConstraintMetadata(
    val tableName: String,
    val constraintName: String,
    val isValidated: Boolean,
    val isEnforced: Boolean,
)

private data class PartialIndexMetadata(
    val isValid: Boolean,
    val isReady: Boolean,
    val predicate: String?,
    val definition: String,
)

class SchemaSecurityHardeningRealDatabaseTest {
    private val secureRandom = SecureRandom()
    private val hexFormat = HexFormat.of()

    @Test
    fun `Flyway applies V1 cleanly with modern column types`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            tx.transactional {
                assertFlywayAppliedVersions()
                assertNoLegacyColumnTypes()
            }
        }
    }

    @Test
    fun `V1 validates and enforces all 7 security CHECK constraints and rejects invalid rows`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            tx.transactional {
                assertValidatedSecurityChecks()
            }

            assertUsersCheckRejections(tx)
            assertOutboxCheckRejections(tx)
            assertDeviceInstallationPlatformCheckRejection(tx)
            assertRefreshTokenFamilyExpiryCheckRejection(tx)
            assertPasswordResetTokenUsedAtCheckRejection(tx)
        }
    }

    @Test
    fun `V1 creates valid ready partial index refresh_tokens_active_user_family_idx`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val index =
                tx.transactional {
                    queryRows(
                        """
                            SELECT
                                idx.indisvalid,
                                idx.indisready,
                                pg_get_expr(idx.indpred, idx.indrelid),
                                pg_get_indexdef(idx.indexrelid)
                            FROM pg_index AS idx
                            INNER JOIN pg_class AS cls ON cls.oid = idx.indexrelid
                            WHERE cls.relnamespace = 'public'::regnamespace
                              AND cls.relname = 'refresh_tokens_active_user_family_idx'
                        """.trimIndent(),
                    ) { rs ->
                        PartialIndexMetadata(
                            isValid = rs.getBoolean(1),
                            isReady = rs.getBoolean(2),
                            predicate = rs.getString(3),
                            definition = rs.getString(4),
                        )
                    }.singleOrNull()
                }

            val actualIndex = assertNotNull(index, "Expected refresh_tokens_active_user_family_idx in pg_index")
            assertTrue(actualIndex.isValid, "Index must be indisvalid = true")
            assertTrue(actualIndex.isReady, "Index must be indisready = true")

            val predicate = assertNotNull(actualIndex.predicate, "Index must be a partial index")
            assertTrue(
                "is_revoked = false" in predicate.lowercase(Locale.ROOT),
                "Expected partial predicate to contain 'is_revoked = false', got '$predicate'",
            )
            assertTrue(
                "ON public.refresh_tokens" in actualIndex.definition &&
                    "(user_id, family_id)" in actualIndex.definition,
                "Unexpected index definition: ${actualIndex.definition}",
            )
        }
    }

    @Test
    fun `activeTokenFamilyExpiresAt uses partial index refresh_tokens_active_user_family_idx even on generic plan`() {
        skipIfNoDocker()

        withRealDatabaseDataSource { _, tx, dataSource ->
            val repository = UserRepositoryI()
            val baseTime = Instant.parse("2026-06-01T12:00:00Z")
            val activeFamilyId = UUID.randomUUID().toString()
            val revokedFamilyId = UUID.randomUUID().toString()
            val expiredFamilyId = UUID.randomUUID().toString()
            val activeFamilyExpiry = baseTime.plusSeconds(ACTIVE_FAMILY_EXPIRY_SECONDS)

            seedRefreshTokensForPlanTest(
                tx = tx,
                repository = repository,
                baseTime = baseTime,
                activeFamilyId = activeFamilyId,
                revokedFamilyId = revokedFamilyId,
                expiredFamilyId = expiredFamilyId,
                activeFamilyExpiry = activeFamilyExpiry,
            )

            assertActiveTokenFamilyExpiresAtSqlAndResult(
                tx = tx,
                repository = repository,
                queryTime = baseTime,
                activeFamilyId = activeFamilyId,
                revokedFamilyId = revokedFamilyId,
                expiredFamilyId = expiredFamilyId,
                expectedExpiry = activeFamilyExpiry,
            )

            assertGenericPlanUsesActivePartialIndex(
                dataSource = dataSource,
                userId = 1L,
                familyId = activeFamilyId,
                databaseNow = baseTime,
            )
        }
    }

    private fun assertFlywayAppliedVersions() {
        val applied =
            queryRows(
                """
                    SELECT version, success
                    FROM flyway_schema_history
                    WHERE version IS NOT NULL
                    ORDER BY installed_rank
                """.trimIndent(),
            ) { rs ->
                rs.getString(1) to rs.getBoolean(2)
            }
        assertEquals(
            listOf("1" to true),
            applied,
        )
    }

    private fun assertNoLegacyColumnTypes() {
        val legacyCount =
            queryLong(
                """
                    SELECT COUNT(*)
                    FROM information_schema.columns
                    WHERE table_schema = 'public'
                      AND table_name <> 'flyway_schema_history'
                      AND data_type IN ('character varying', 'timestamp without time zone')
                """.trimIndent(),
            )
        assertEquals(0L, legacyCount, "No VARCHAR or naive TIMESTAMP columns may exist in public")
    }

    private fun assertValidatedSecurityChecks() {
        val expectedConstraints =
            listOf(
                ConstraintMetadata(
                    tableName = "device_installations",
                    constraintName = "device_installations_platform_check",
                    isValidated = true,
                    isEnforced = true,
                ),
                ConstraintMetadata(
                    tableName = "password_reset_tokens",
                    constraintName = "password_reset_tokens_used_at_check",
                    isValidated = true,
                    isEnforced = true,
                ),
                ConstraintMetadata(
                    tableName = "refresh_tokens",
                    constraintName = "refresh_tokens_family_expires_at_check",
                    isValidated = true,
                    isEnforced = true,
                ),
                ConstraintMetadata(
                    tableName = "user_email_outbox",
                    constraintName = "user_email_outbox_attempt_count_nonnegative_check",
                    isValidated = true,
                    isEnforced = true,
                ),
                ConstraintMetadata(
                    tableName = "user_email_outbox",
                    constraintName = "user_email_outbox_email_type_check",
                    isValidated = true,
                    isEnforced = true,
                ),
                ConstraintMetadata(
                    tableName = "users",
                    constraintName = "users_failed_login_attempts_nonnegative_check",
                    isValidated = true,
                    isEnforced = true,
                ),
                ConstraintMetadata(
                    tableName = "users",
                    constraintName = "users_role_check",
                    isValidated = true,
                    isEnforced = true,
                ),
            )
        val actualConstraints =
            queryRows(
                """
                    SELECT c.relname, con.conname, con.convalidated, con.conenforced
                    FROM pg_constraint AS con
                    INNER JOIN pg_class AS c ON c.oid = con.conrelid
                    WHERE c.relnamespace = 'public'::regnamespace
                      AND con.contype = 'c'
                      AND con.conname IN (
                          'users_role_check',
                          'users_failed_login_attempts_nonnegative_check',
                          'user_email_outbox_email_type_check',
                          'user_email_outbox_attempt_count_nonnegative_check',
                          'device_installations_platform_check',
                          'refresh_tokens_family_expires_at_check',
                          'password_reset_tokens_used_at_check'
                      )
                    ORDER BY c.relname, con.conname
                """.trimIndent(),
            ) { rs ->
                ConstraintMetadata(
                    tableName = rs.getString(1),
                    constraintName = rs.getString(2),
                    isValidated = rs.getBoolean(3),
                    isEnforced = rs.getBoolean(4),
                )
            }
        assertEquals(expectedConstraints, actualConstraints)
    }

    private suspend fun assertUsersCheckRejections(tx: TransactionalRunner) {
        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO users (email, "name", password_hash, "role")
                    VALUES (?, 'Invalid Role User', ?, 'ADMIN')
                """.trimIndent(),
            expectedConstraint = "users_role_check",
            args =
                listOf(
                    VarCharColumnType() to "invalid-role-${UUID.randomUUID()}@example.com",
                    VarCharColumnType() to UUID.randomUUID().toString(),
                ),
        )
        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO users (email, "name", password_hash, "role", failed_login_attempts)
                    VALUES (?, 'Negative Attempts User', ?, 'BUYER', -1)
                """.trimIndent(),
            expectedConstraint = "users_failed_login_attempts_nonnegative_check",
            args =
                listOf(
                    VarCharColumnType() to "negative-attempts-${UUID.randomUUID()}@example.com",
                    VarCharColumnType() to UUID.randomUUID().toString(),
                ),
        )
    }

    private suspend fun assertOutboxCheckRejections(tx: TransactionalRunner) {
        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO user_email_outbox (
                        user_id, expires_at, created_at, next_attempt_at,
                        email_type, token_hash, encrypted_token
                    )
                    VALUES (1, now() + INTERVAL '1 hour', now(), now(), 'MARKETING', ?, ?)
                """.trimIndent(),
            expectedConstraint = "user_email_outbox_email_type_check",
            args =
                listOf(
                    VarCharColumnType() to randomLowerHex(HASH_BYTE_LENGTH),
                    VarCharColumnType() to UUID.randomUUID().toString(),
                ),
        )
        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO user_email_outbox (
                        user_id, expires_at, created_at, next_attempt_at,
                        attempt_count, email_type, token_hash, encrypted_token
                    )
                    VALUES (1, now() + INTERVAL '1 hour', now(), now(), -1, 'VERIFICATION', ?, ?)
                """.trimIndent(),
            expectedConstraint = "user_email_outbox_attempt_count_nonnegative_check",
            args =
                listOf(
                    VarCharColumnType() to randomLowerHex(HASH_BYTE_LENGTH),
                    VarCharColumnType() to UUID.randomUUID().toString(),
                ),
        )
    }

    private suspend fun assertDeviceInstallationPlatformCheckRejection(tx: TransactionalRunner) {
        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO device_installations (
                        user_id, created_at, updated_at, installation_id, installation_id_hash, platform
                    )
                    VALUES (1, now(), now(), ?, ?, 'WEB')
                """.trimIndent(),
            expectedConstraint = "device_installations_platform_check",
            args =
                listOf(
                    VarCharColumnType() to UUID.randomUUID().toString(),
                    VarCharColumnType() to randomLowerHex(HASH_BYTE_LENGTH),
                ),
        )
    }

    private suspend fun assertRefreshTokenFamilyExpiryCheckRejection(tx: TransactionalRunner) {
        val boundaryExpiry = Instant.now().plusSeconds(BOUNDARY_EXPIRY_SECONDS)
        val boundaryInserted =
            tx.transactional {
                RefreshTokensTable
                    .insert { row ->
                        row[userId] = 1L
                        row[token] = randomLowerHex(HASH_BYTE_LENGTH)
                        row[familyId] = UUID.randomUUID().toString()
                        row[createdAt] = Instant.now()
                        row[expiresAt] = boundaryExpiry
                        row[familyExpiresAt] = boundaryExpiry
                    }.insertedCount
            }
        assertEquals(1, boundaryInserted)

        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO refresh_tokens (
                        user_id, created_at, expires_at, family_expires_at, token, family_id
                    )
                    VALUES (1, now(), now() + INTERVAL '2 hours', now() + INTERVAL '1 hour', ?, ?)
                """.trimIndent(),
            expectedConstraint = "refresh_tokens_family_expires_at_check",
            args =
                listOf(
                    VarCharColumnType() to randomLowerHex(HASH_BYTE_LENGTH),
                    VarCharColumnType() to UUID.randomUUID().toString(),
                ),
        )
    }

    private suspend fun seedRefreshTokensForPlanTest(
        tx: TransactionalRunner,
        repository: UserRepositoryI,
        baseTime: Instant,
        activeFamilyId: String,
        revokedFamilyId: String,
        expiredFamilyId: String,
        activeFamilyExpiry: Instant,
    ) {
        tx.transactional {
            repository.saveRefreshToken(
                userId = 1L,
                token = randomLowerHex(HASH_BYTE_LENGTH),
                familyId = revokedFamilyId,
                tokenExpiresAt = baseTime.plusSeconds(ACTIVE_TOKEN_EXPIRY_SECONDS),
                familyExpiresAt = activeFamilyExpiry,
            )
            repeat(DECOY_REVOKED_TOKEN_COUNT) {
                repository.saveRefreshToken(
                    userId = 1L,
                    token = randomLowerHex(HASH_BYTE_LENGTH),
                    familyId = UUID.randomUUID().toString(),
                    tokenExpiresAt = baseTime.plusSeconds(ACTIVE_TOKEN_EXPIRY_SECONDS),
                    familyExpiresAt = activeFamilyExpiry,
                )
            }
            repository.revokeAllTokensForUser(userId = 1L)

            repository.saveRefreshToken(
                userId = 1L,
                token = randomLowerHex(HASH_BYTE_LENGTH),
                familyId = expiredFamilyId,
                tokenExpiresAt = baseTime.minusSeconds(EXPIRED_TOKEN_SECONDS),
                familyExpiresAt = activeFamilyExpiry,
            )
            repository.saveRefreshToken(
                userId = 1L,
                token = randomLowerHex(HASH_BYTE_LENGTH),
                familyId = activeFamilyId,
                tokenExpiresAt = baseTime.plusSeconds(ACTIVE_TOKEN_EXPIRY_SECONDS),
                familyExpiresAt = activeFamilyExpiry,
            )
            TransactionManager.current().exec("ANALYZE refresh_tokens")
        }
    }

    private suspend fun assertActiveTokenFamilyExpiresAtSqlAndResult(
        tx: TransactionalRunner,
        repository: UserRepositoryI,
        queryTime: Instant,
        activeFamilyId: String,
        revokedFamilyId: String,
        expiredFamilyId: String,
        expectedExpiry: Instant,
    ) {
        tx.transactional {
            val (activeExpiry, capturedSql) =
                captureExecutedSql {
                    repository.activeTokenFamilyExpiresAt(
                        userId = 1L,
                        familyId = activeFamilyId,
                        databaseNow = queryTime,
                    )
                }
            assertInstantMatchesPostgresPrecision(expectedExpiry, assertNotNull(activeExpiry))
            assertEquals(1, capturedSql.size, "Expected 1 SQL query from activeTokenFamilyExpiresAt")
            val normalizedSql = capturedSql.single().lowercase(Locale.ROOT)
            assertTrue(
                "is_revoked = false" in normalizedSql && "is_revoked = ?" !in normalizedSql,
                "Expected literal 'is_revoked = FALSE' in SQL, got: ${capturedSql.single()}",
            )
            assertNull(
                repository.activeTokenFamilyExpiresAt(
                    userId = 1L,
                    familyId = revokedFamilyId,
                    databaseNow = queryTime,
                ),
            )
            assertNull(
                repository.activeTokenFamilyExpiresAt(
                    userId = 1L,
                    familyId = expiredFamilyId,
                    databaseNow = queryTime,
                ),
            )
        }
    }

    private fun assertGenericPlanUsesActivePartialIndex(
        dataSource: DataSource,
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ) {
        dataSource.connection.use { connection ->
            val previousAutoCommit = connection.autoCommit
            connection.autoCommit = false
            try {
                runGenericPlanCheckOnConnection(
                    connection = connection,
                    userId = userId,
                    familyId = familyId,
                    databaseNow = databaseNow,
                )
            } finally {
                connection.rollback()
                connection.autoCommit = previousAutoCommit
            }
        }
    }

    private fun runGenericPlanCheckOnConnection(
        connection: Connection,
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ) {
        connection.createStatement().use { stmt ->
            stmt.execute("SET LOCAL enable_seqscan = off")
        }

        connection.prepareStatement(ACTIVE_TOKEN_FAMILY_EXPIRY_SQL).use { prepared ->
            prepared.unwrap(PGStatement::class.java).prepareThreshold = 1
            executePreparedFamilyQueries(
                prepared = prepared,
                userId = userId,
                familyId = familyId,
                databaseNow = databaseNow,
            )

            val preparedStatementName = findPreparedStatementName(connection)
            connection.createStatement().use { stmt ->
                stmt.execute("SET LOCAL plan_cache_mode = force_generic_plan")
            }
            val explainPlan =
                explainPreparedExecution(
                    connection = connection,
                    preparedStatementName = preparedStatementName,
                    userId = userId,
                    familyId = familyId,
                    databaseNow = databaseNow,
                ).joinToString(separator = "\n")
            assertTrue(
                "refresh_tokens_active_user_family_idx" in explainPlan &&
                    "Seq Scan" !in explainPlan,
                "Expected generic plan to use refresh_tokens_active_user_family_idx:\n$explainPlan",
            )
            assertGenericPlanExecuted(connection, preparedStatementName)
        }
    }

    private fun executePreparedFamilyQueries(
        prepared: PreparedStatement,
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ) {
        val utcNow = OffsetDateTime.ofInstant(databaseNow, ZoneOffset.UTC)
        repeat(GENERIC_PLAN_EXECUTION_COUNT) {
            prepared.setLong(PARAM_USER_ID, userId)
            prepared.setString(PARAM_FAMILY_ID, familyId)
            prepared.setObject(PARAM_EXPIRES_AT, utcNow)
            prepared.setObject(PARAM_FAMILY_EXPIRES_AT, utcNow)
            prepared.executeQuery().use { rs ->
                assertTrue(rs.next(), "Expected active refresh token row on prepared run")
            }
        }
    }

    private fun findPreparedStatementName(connection: Connection): String {
        val query =
            """
                SELECT name
                FROM pg_prepared_statements
                WHERE statement LIKE '%refresh_tokens%'
                  AND statement LIKE '%is_revoked = FALSE%'
                ORDER BY prepare_time DESC
                LIMIT 1
            """.trimIndent()
        connection.createStatement().use { stmt ->
            stmt.executeQuery(query).use { rs ->
                assertTrue(rs.next(), "Expected pgjdbc server-side prepared statement in pg_prepared_statements")
                val name = rs.getString(1)
                assertTrue(
                    PREPARED_NAME_REGEX.matches(name),
                    "Unexpected prepared statement identifier: $name",
                )
                return name
            }
        }
    }

    private fun explainPreparedExecution(
        connection: Connection,
        preparedStatementName: String,
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ): List<String> {
        val quotedName = "\"$preparedStatementName\""
        val escapedFamilyId = familyId.replace("'", "''")
        val utcTimestamp = OffsetDateTime.ofInstant(databaseNow, ZoneOffset.UTC).toString()
        val explainSql =
            "EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT) " +
                "EXECUTE $quotedName($userId::bigint, '$escapedFamilyId', " +
                "'$utcTimestamp'::timestamptz, '$utcTimestamp'::timestamptz)"
        return connection.createStatement().use { stmt ->
            stmt.executeQuery(explainSql).use(::readPlanLines)
        }
    }

    private fun readPlanLines(rs: ResultSet): List<String> =
        buildList {
            while (rs.next()) {
                add(rs.getString(1))
            }
        }

    private fun assertGenericPlanExecuted(
        connection: Connection,
        preparedStatementName: String,
    ) {
        val query =
            """
                SELECT generic_plans
                FROM pg_prepared_statements
                WHERE name = ?
            """.trimIndent()
        connection.prepareStatement(query).use { stmt ->
            stmt.setString(1, preparedStatementName)
            stmt.executeQuery().use { rs ->
                assertTrue(rs.next(), "Prepared statement $preparedStatementName missing from pg_prepared_statements")
                assertTrue(
                    rs.getLong(1) >= 1L,
                    "Expected at least 1 generic plan execution for $preparedStatementName",
                )
            }
        }
    }

    private suspend fun assertPasswordResetTokenUsedAtCheckRejection(tx: TransactionalRunner) {
        assertInsertCheckRejected(
            tx = tx,
            sql =
                """
                    INSERT INTO password_reset_tokens (
                        user_id, expires_at, used_at, created_at, used, token
                    )
                    VALUES (1, now() + INTERVAL '1 hour', now(), now(), FALSE, ?)
                """.trimIndent(),
            expectedConstraint = "password_reset_tokens_used_at_check",
            args = listOf(VarCharColumnType() to randomLowerHex(HASH_BYTE_LENGTH)),
        )
    }

    private suspend fun assertInsertCheckRejected(
        tx: TransactionalRunner,
        sql: String,
        expectedConstraint: String,
        args: List<Pair<IColumnType<*>, Any?>> = emptyList(),
    ) {
        val failure =
            assertFails {
                tx.transactional {
                    TransactionManager.current().exec(
                        stmt = sql,
                        args = args,
                        explicitStatementType = StatementType.INSERT,
                    )
                }
            }
        assertSqlState(
            failure = failure,
            sqlState = SQLSTATE_CHECK_VIOLATION,
            expectedConstraint = expectedConstraint,
        )
    }

    private fun randomLowerHex(byteLength: Int): String {
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return hexFormat.formatHex(bytes)
    }

    private fun queryLong(sql: String): Long = queryRows(sql) { rs -> rs.getLong(1) }.single()

    private fun <T> queryRows(
        sql: String,
        args: List<Pair<IColumnType<*>, Any?>> = emptyList(),
        mapper: (ResultSet) -> T,
    ): List<T> =
        TransactionManager
            .current()
            .exec(
                stmt = sql,
                args = args,
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                buildList {
                    while (rs.next()) {
                        add(mapper(rs))
                    }
                }
            }.orEmpty()

    private fun assertSqlState(
        failure: Throwable,
        sqlState: String,
        expectedConstraint: String? = null,
    ) {
        assertSqlState(
            failure = failure,
            sqlState = sqlState,
            expectedConstraints = expectedConstraint?.let(::setOf).orEmpty(),
        )
    }

    private fun assertSqlState(
        failure: Throwable,
        sqlState: String,
        expectedConstraints: Set<String>,
    ) {
        val matchingExceptions =
            generateSequence<Throwable>(failure) { throwable -> throwable.cause }
                .filterIsInstance<SQLException>()
                .filter { exception -> exception.sqlState == sqlState }
                .toList()
        assertTrue(
            matchingExceptions.isNotEmpty(),
            "Expected PostgreSQL SQLSTATE $sqlState but got $failure",
        )
        if (expectedConstraints.isNotEmpty()) {
            val actualConstraints =
                matchingExceptions
                    .filterIsInstance<PSQLException>()
                    .mapNotNull { psqlException ->
                        val constraintName: String? = psqlException.serverErrorMessage?.constraint
                        constraintName
                    }
            assertTrue(
                actualConstraints.any { constraint -> constraint in expectedConstraints },
                "Expected one of $expectedConstraints for SQLSTATE $sqlState, got $actualConstraints ($failure)",
            )
        }
    }
}
