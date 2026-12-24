/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.health.routing.infrastructureRoutes
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DatabaseFactoryRealDatabaseTest {
    @Test
    fun `configures pgjdbc properties session timeouts defaultMaxAttempts 1 clock and ready probe`() {
        skipIfNoDocker()

        PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine")).use { postgres ->
            postgres.start()

            val dbConfig =
                AppConfig.Database(
                    url = postgres.jdbcUrl,
                    user = postgres.username,
                    password = postgres.password,
                    statementTimeoutMs = 12_345,
                    lockTimeoutMs = 2_345,
                    idleInTransactionTimeoutMs = 25_678,
                    transactionTimeoutMs = 45_678,
                )

            DatabaseFactory.runFlywayMigration(dbConfig)

            DatabaseFactory
                .createHikariDataSource(
                    config = dbConfig,
                    poolSize = 4,
                    applicationName = "mozgobolt-test",
                ).use { dataSource ->
                    assertEquals("MozgoBolt-Pool", dataSource.poolName)
                    assertEquals(55_678L, dataSource.leakDetectionThreshold)
                    assertEquals("mozgobolt-test", dataSource.dataSourceProperties.getProperty("ApplicationName"))
                    assertEquals("true", dataSource.dataSourceProperties.getProperty("reWriteBatchedInserts"))
                    assertEquals("never", dataSource.dataSourceProperties.getProperty("autosave"))
                    assertEquals("true", dataSource.dataSourceProperties.getProperty("tcpKeepAlive"))
                    assertEquals("5", dataSource.dataSourceProperties.getProperty("connectTimeout"))
                    assertEquals("5", dataSource.dataSourceProperties.getProperty("cancelSignalTimeout"))
                    assertEquals("22", dataSource.dataSourceProperties.getProperty("socketTimeout"))
                    assertEquals(null, dataSource.connectionInitSql)
                    assertCustomPoolLeakDetection(dbConfig)
                    assertMaintenanceDataSource(dbConfig)
                    verifyConfiguredRuntime(dataSource, dbConfig)
                }
        }
    }

    private fun assertMaintenanceDataSource(dbConfig: AppConfig.Database) {
        DatabaseFactory.createMaintenanceDataSource(dbConfig).use { maintenancePool ->
            assertEquals("MozgoBolt-Maintenance-Pool", maintenancePool.poolName)
            assertEquals(2, maintenancePool.maximumPoolSize)
            assertEquals("mozgobolt-maintenance", maintenancePool.dataSourceProperties.getProperty("ApplicationName"))
            assertEquals("70", maintenancePool.dataSourceProperties.getProperty("socketTimeout"))
            assertEquals(null, maintenancePool.connectionInitSql)

            val (activeSettings, postResetSettings) =
                PartitionMaintenanceSupport.withAutoCommitConnection(maintenancePool) { connection ->
                    connection.createStatement().use { statement ->
                        val lockTimeout =
                            statement.executeQuery("SHOW lock_timeout").use { rs ->
                                check(rs.next())
                                rs.getString(1)
                            }
                        val statementTimeout =
                            statement.executeQuery("SHOW statement_timeout").use { rs ->
                                check(rs.next())
                                rs.getString(1)
                            }
                        lockTimeout to statementTimeout
                    }
                } to
                    maintenancePool.connection.use { connection ->
                        connection.createStatement().use { statement ->
                            val lockTimeout =
                                statement.executeQuery("SHOW lock_timeout").use { rs ->
                                    check(rs.next())
                                    rs.getString(1)
                                }
                            val statementTimeout =
                                statement.executeQuery("SHOW statement_timeout").use { rs ->
                                    check(rs.next())
                                    rs.getString(1)
                                }
                            lockTimeout to statementTimeout
                        }
                    }

            assertEquals("5s" to "1min", activeSettings)
            assertEquals("0" to "0", postResetSettings)
        }
    }

    private fun assertCustomPoolLeakDetection(dbConfig: AppConfig.Database) {
        DatabaseFactory
            .createHikariDataSource(
                config = dbConfig.copy(transactionTimeoutMs = 15_000),
                poolSize = 2,
                poolName = "Custom-Test-Pool",
            ).use { customPool ->
                assertEquals("Custom-Test-Pool", customPool.poolName)
                assertEquals(45_000L, customPool.leakDetectionThreshold)
            }
    }

    private fun verifyConfiguredRuntime(
        dataSource: HikariDataSource,
        dbConfig: AppConfig.Database,
    ) {
        val database = DatabaseFactory.createDatabase(dataSource, queryTimeoutSeconds = 12)
        val tx = ExposedTransactionalRunner(database, sessionTimeouts = dbConfig.toSessionTimeouts())
        try {
            runBlocking { verifyTransactionSettingsAndRetries(database, tx) }
            assertReadyEndpoint(tx)
        } finally {
            TransactionManager.closeAndUnregister(database)
        }
    }

    private suspend fun verifyTransactionSettingsAndRetries(
        database: Database,
        tx: ExposedTransactionalRunner,
    ) {
        val settings =
            tx.transactional {
                mapOf(
                    "statement_timeout" to showSetting("statement_timeout"),
                    "lock_timeout" to showSetting("lock_timeout"),
                    "idle_in_transaction_session_timeout" to
                        showSetting("idle_in_transaction_session_timeout"),
                    "transaction_timeout" to showSetting("transaction_timeout"),
                    "application_name" to showSetting("application_name"),
                )
            }

        assertEquals("12345ms", settings["statement_timeout"])
        assertEquals("2345ms", settings["lock_timeout"])
        assertEquals("25678ms", settings["idle_in_transaction_session_timeout"])
        assertEquals("45678ms", settings["transaction_timeout"])
        assertEquals("mozgobolt-test", settings["application_name"])

        val clockSample =
            tx.transactional {
                val first = PostgresDatabaseClock.now()
                val second = PostgresDatabaseClock.now()
                first to second
            }
        assertTrue(
            Duration.between(clockSample.first, Instant.now()).abs() < Duration.ofMinutes(1),
        )
        assertFalse(clockSample.second.isBefore(clockSample.first))

        val attemptsOnUniqueViolation = AtomicInteger(0)
        val inviteCode = "UNIQ0001"
        val companyId =
            tx.transactional {
                CompaniesTable
                    .insertAndGetId { row ->
                        row[CompaniesTable.name] = "Original"
                        row[CompaniesTable.inviteCode] = inviteCode
                        row[CompaniesTable.createdAt] = PostgresDatabaseClock.now()
                    }.value
            }

        assertFailsWith<ExposedSQLException> {
            tx.transactional {
                attemptsOnUniqueViolation.incrementAndGet()
                CompaniesTable.insert { row ->
                    row[CompaniesTable.name] = "Duplicate"
                    row[CompaniesTable.inviteCode] = inviteCode
                    row[CompaniesTable.createdAt] = PostgresDatabaseClock.now()
                }
            }
        }
        assertEquals(1, attemptsOnUniqueViolation.get())

        verifyLockTimeoutRetry(database, tx, companyId)
        verifyNestedRetryingBypass(database, tx, companyId)
        verifyDeadlockRetry(tx)
        verifyNestedTransactionSharing(database, tx)
    }

    private fun assertReadyEndpoint(tx: ExposedTransactionalRunner) {
        testApplication {
            application { registerReadyRoutes(tx) }
            val response = client.get("/ready")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("ready"))
        }
    }

    private fun Application.registerReadyRoutes(tx: ExposedTransactionalRunner) {
        install(ContentNegotiation) { json() }
        routing { infrastructureRoutes(tx) }
    }

    @Test
    fun `runFlywayMigration uses directUrl and runner applies SET LOCAL after DISCARD ALL`() {
        skipIfNoDocker()

        PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine")).use { postgres ->
            postgres.start()

            val configured =
                AppConfig.Database(
                    url = "jdbc:postgresql://127.0.0.1:1/unreachable",
                    user = "unused_app_user",
                    password = UUID.randomUUID().toString(),
                    directUrl = postgres.jdbcUrl,
                    migrationUser = postgres.username,
                    migrationPassword = postgres.password,
                    statementTimeoutMs = 9_876,
                    lockTimeoutMs = 1_234,
                    idleInTransactionTimeoutMs = 18_765,
                    transactionTimeoutMs = 34_567,
                )

            DatabaseFactory.runFlywayMigration(configured)

            val runtimeConfig =
                configured.copy(
                    url = postgres.jdbcUrl,
                    user = postgres.username,
                    password = postgres.password,
                )
            DatabaseFactory
                .createHikariDataSource(
                    config = runtimeConfig,
                    poolSize = 1,
                    applicationName = "mozgobolt-set-local-test",
                ).use { dataSource ->
                    verifyTimeoutsAfterDiscardAll(dataSource, runtimeConfig)
                }
        }
    }

    private fun verifyTimeoutsAfterDiscardAll(
        dataSource: HikariDataSource,
        runtimeConfig: AppConfig.Database,
    ) {
        dataSource.connection.use { connection ->
            connection.autoCommit = true
            connection.createStatement().use { statement ->
                statement.execute("DISCARD ALL")
            }
            connection.autoCommit = false
        }

        val database = DatabaseFactory.createDatabase(dataSource, queryTimeoutSeconds = 10)
        val tx =
            ExposedTransactionalRunner(
                database = database,
                sessionTimeouts = runtimeConfig.toSessionTimeouts(),
            )
        try {
            runBlocking { verifyTimeoutsAfterDiscardAll(database, tx) }
        } finally {
            TransactionManager.closeAndUnregister(database)
        }
    }

    private suspend fun verifyTimeoutsAfterDiscardAll(
        database: Database,
        tx: ExposedTransactionalRunner,
    ) {
        val preResetStatementTimeout =
            suspendTransaction(db = database) {
                val migrationCount =
                    checkNotNull(
                        TransactionManager.current().exec(
                            stmt = "SELECT COUNT(*) FROM flyway_schema_history",
                            explicitStatementType = StatementType.SELECT,
                        ) { rs ->
                            if (rs.next()) rs.getLong(1) else null
                        },
                    )
                assertTrue(migrationCount >= 1L)
                showSetting("statement_timeout")
            }
        assertEquals("0", preResetStatementTimeout)

        val expectedTimeouts =
            mapOf(
                "statement_timeout" to "9876ms",
                "lock_timeout" to "1234ms",
                "idle_in_transaction_session_timeout" to "18765ms",
                "transaction_timeout" to "34567ms",
            )

        assertEquals(expectedTimeouts, tx.transactional { readTimeoutSettings() })
        assertEquals(expectedTimeouts, tx.transactionalReadOnlySnapshot { readTimeoutSettings() })
        assertEquals(
            expectedTimeouts,
            tx.transactionalWithOutcome { TransactionOutcome.Commit(readTimeoutSettings()) },
        )

        val postTxStatementTimeout =
            suspendTransaction(db = database) {
                showSetting("statement_timeout")
            }
        assertEquals("0", postTxStatementTimeout)
    }

    private suspend fun verifyLockTimeoutRetry(
        database: Database,
        tx: ExposedTransactionalRunner,
        companyId: Long,
    ) {
        val retryAttempts = AtomicInteger(0)
        val lockHeld = CompletableDeferred<Unit>()
        val firstAttemptFailed = CompletableDeferred<Unit>()
        val lockedId =
            withTimeout(10.seconds) {
                val holder =
                    async(Dispatchers.IO) {
                        suspendTransaction(db = database) {
                            lockCompanyRow(companyId)
                            lockHeld.complete(Unit)
                            firstAttemptFailed.await()
                        }
                    }
                try {
                    lockHeld.await()
                    val result =
                        tx.transactionalRetrying(maxAttempts = 6) {
                            retryAttempts.incrementAndGet()
                            try {
                                lockCompanyRowNoWait(companyId)
                            } catch (failure: ExposedSQLException) {
                                firstAttemptFailed.complete(Unit)
                                throw failure
                            }
                        }
                    firstAttemptFailed.complete(Unit)
                    holder.await()
                    result
                } finally {
                    firstAttemptFailed.complete(Unit)
                }
            }
        assertEquals(companyId, lockedId)
        assertTrue(retryAttempts.get() >= 2)
    }

    private suspend fun verifyNestedRetryingBypass(
        database: Database,
        tx: ExposedTransactionalRunner,
        companyId: Long,
    ) {
        val nestedBypassAttempts = AtomicInteger(0)
        val lockHeld = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        withTimeout(10.seconds) {
            val holder =
                async(Dispatchers.IO) {
                    suspendTransaction(db = database) {
                        lockCompanyRow(companyId)
                        lockHeld.complete(Unit)
                        releaseLock.await()
                    }
                }
            try {
                lockHeld.await()
                val thrown =
                    assertFailsWith<ExposedSQLException> {
                        tx.transactional {
                            tx.transactionalRetrying(maxAttempts = 3) {
                                nestedBypassAttempts.incrementAndGet()
                                lockCompanyRowNoWait(companyId)
                            }
                        }
                    }
                assertTrue(hasSqlState(thrown, "55P03"))
                assertEquals(1, nestedBypassAttempts.get())
                releaseLock.complete(Unit)
                holder.await()
            } finally {
                releaseLock.complete(Unit)
            }
        }
    }

    private suspend fun verifyDeadlockRetry(tx: ExposedTransactionalRunner) {
        val companyAId =
            tx.transactional {
                CompaniesTable
                    .insertAndGetId { row ->
                        row[CompaniesTable.name] = "Deadlock A"
                        row[CompaniesTable.inviteCode] = "DEAD0001"
                        row[CompaniesTable.createdAt] = PostgresDatabaseClock.now()
                    }.value
            }
        val companyBId =
            tx.transactional {
                CompaniesTable
                    .insertAndGetId { row ->
                        row[CompaniesTable.name] = "Deadlock B"
                        row[CompaniesTable.inviteCode] = "DEAD0002"
                        row[CompaniesTable.createdAt] = PostgresDatabaseClock.now()
                    }.value
            }
        val lockedA = CompletableDeferred<Unit>()
        val lockedB = CompletableDeferred<Unit>()
        val attemptsA = AtomicInteger(0)
        val attemptsB = AtomicInteger(0)
        val deadlockObserved = AtomicBoolean(false)
        val pair =
            withTimeout(10.seconds) {
                val first =
                    async(Dispatchers.IO) {
                        runDeadlockParticipant(
                            tx = tx,
                            firstId = companyAId,
                            secondId = companyBId,
                            ownLocked = lockedA,
                            peerLocked = lockedB,
                            attempts = attemptsA,
                            deadlockObserved = deadlockObserved,
                        )
                    }
                val second =
                    async(Dispatchers.IO) {
                        runDeadlockParticipant(
                            tx = tx,
                            firstId = companyBId,
                            secondId = companyAId,
                            ownLocked = lockedB,
                            peerLocked = lockedA,
                            attempts = attemptsB,
                            deadlockObserved = deadlockObserved,
                        )
                    }
                try {
                    awaitAll(first, second)
                } finally {
                    lockedA.complete(Unit)
                    lockedB.complete(Unit)
                }
            }
        assertEquals(listOf(companyAId, companyBId), pair)
        assertTrue(deadlockObserved.get(), "Expected PostgreSQL 40P01 deadlock retry")
        assertTrue(attemptsA.get() + attemptsB.get() >= 3)
    }

    private suspend fun runDeadlockParticipant(
        tx: ExposedTransactionalRunner,
        firstId: Long,
        secondId: Long,
        ownLocked: CompletableDeferred<Unit>,
        peerLocked: CompletableDeferred<Unit>,
        attempts: AtomicInteger,
        deadlockObserved: AtomicBoolean,
    ): Long =
        tx.transactionalRetrying(maxAttempts = 4) {
            attempts.incrementAndGet()
            try {
                lockCompanyRow(firstId)
                ownLocked.complete(Unit)
                peerLocked.await()
                lockCompanyRow(secondId)
                firstId
            } catch (failure: ExposedSQLException) {
                if (hasSqlState(failure, "40P01")) deadlockObserved.set(true)
                throw failure
            }
        }

    private suspend fun verifyNestedTransactionSharing(
        database: Database,
        tx: ExposedTransactionalRunner,
    ) {
        tx.transactionalWithOutcome {
            val outerTx = TransactionManager.current()
            val outerXid = currentTransactionId()
            suspendTransaction(db = database) {
                assertSame(outerTx, TransactionManager.current())
                assertEquals(outerXid, currentTransactionId())
                CompaniesTable.insert { row ->
                    row[CompaniesTable.name] = "Rolled Back Nested"
                    row[CompaniesTable.inviteCode] = "NESTED01"
                    row[CompaniesTable.createdAt] = PostgresDatabaseClock.now()
                }
            }
            TransactionOutcome.Rollback(Unit)
        }
        val nestedCount =
            tx.transactional {
                CompaniesTable
                    .selectAll()
                    .where { CompaniesTable.inviteCode eq "NESTED01" }
                    .count()
            }
        assertEquals(0L, nestedCount)
    }

    private fun lockCompanyRowNoWait(companyId: Long): Long =
        CompaniesTable
            .select(CompaniesTable.id)
            .where { CompaniesTable.id eq companyId }
            .forUpdate(
                ForUpdateOption.PostgreSQL.ForNoKeyUpdate(
                    mode = ForUpdateOption.PostgreSQL.MODE.NO_WAIT,
                ),
            ).single()[CompaniesTable.id]
            .value

    private fun lockCompanyRow(companyId: Long) {
        CompaniesTable
            .select(CompaniesTable.id)
            .where { CompaniesTable.id eq companyId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate())
            .single()
    }

    private fun hasSqlState(
        failure: Throwable,
        sqlState: String,
    ): Boolean =
        generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<SQLException>()
            .any { it.sqlState == sqlState }

    private fun currentTransactionId(): String =
        checkNotNull(
            TransactionManager.current().exec(
                stmt = "SELECT pg_current_xact_id()::text",
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                if (rs.next()) rs.getString(1) else null
            },
        ) { "PostgreSQL did not return current transaction ID" }

    private fun readTimeoutSettings(): Map<String, String> =
        mapOf(
            "statement_timeout" to showSetting("statement_timeout"),
            "lock_timeout" to showSetting("lock_timeout"),
            "idle_in_transaction_session_timeout" to showSetting("idle_in_transaction_session_timeout"),
            "transaction_timeout" to showSetting("transaction_timeout"),
        )

    private fun showSetting(name: String): String =
        checkNotNull(
            TransactionManager
                .current()
                .exec(
                    stmt = "SHOW $name",
                    explicitStatementType = StatementType.SHOW,
                ) { rs ->
                    if (rs.next()) rs.getString(1) else null
                },
        ) { "PostgreSQL did not return setting $name" }
}
