/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core

import com.mozgobolt.core.database.DatabaseFactory
import com.mozgobolt.core.database.ExposedTransactionalRunner
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.Assume.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

fun skipIfNoDocker() {
    assumeTrue(
        "Docker is not available locally — skipping (this still runs in CI)",
        DockerClientFactory.instance().isDockerAvailable,
    )
}

fun assertInstantMatchesPostgresPrecision(
    expected: Instant,
    actual: Instant,
) {
    assertTrue(
        Duration.between(expected, actual).abs() < Duration.ofNanos(1_000),
        "Expected $actual to be within one microsecond of $expected",
    )
}

/**
 * Runs the full Flyway migration history (including seed data) against a throwaway Postgres, and
 * seeds two generic `users` rows — they land on ids 1 and 2, in insertion order on an otherwise-
 * empty `SERIAL` primary key, which every feature's integration tests rely on when hardcoding
 * `userId` 1/2 for a private/owned resource (e.g. a vehicle's `owner_user_id` foreign key). A real user
 * always exists in production (the id comes off an authenticated JWT); nothing seeds one here
 * automatically. Shared by every feature's own `withRealXDatabase` helper — don't re-copy this.
 */
fun withRealDatabase(block: suspend (Database, TransactionalRunner) -> Unit) {
    withRealDatabaseDataSource { database, tx, _ -> block(database, tx) }
}

fun withRealDatabaseDataSource(block: suspend (Database, TransactionalRunner, DataSource) -> Unit) {
    val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
    postgres.start()

    try {
        val dataSource =
            DatabaseFactory.createHikariDataSource(
                dbUrl = postgres.jdbcUrl,
                dbUser = postgres.username,
                dbPassword = postgres.password,
                poolSize = 5,
            )

        try {
            DatabaseFactory.runFlywayMigration(dataSource)
            withRegisteredDatabase(dataSource) { database ->
                val tx = ExposedTransactionalRunner(database)
                runBlocking {
                    seedDefaultUsers(tx)
                    block(database, tx, dataSource)
                }
            }
        } finally {
            (dataSource as? AutoCloseable)?.close()
        }
    } finally {
        postgres.stop()
    }
}

/**
 * Executes [block] inside an active Exposed transaction while capturing every SQL statement passed
 * to Exposed's [StatementInterceptor.beforeExecution] hook, and returns `block() to capturedSql`.
 */
suspend fun <T> captureExecutedSql(block: suspend () -> T): Pair<T, List<String>> {
    val activeTransaction = TransactionManager.current()
    val executedSql = mutableListOf<String>()
    val interceptor =
        object : StatementInterceptor {
            override fun beforeExecution(
                transaction: Transaction,
                context: StatementContext,
            ) {
                executedSql += context.sql(transaction)
            }
        }
    activeTransaction.registerInterceptor(interceptor)
    return try {
        block() to executedSql.toList()
    } finally {
        activeTransaction.unregisterInterceptor(interceptor)
    }
}

/**
 * Executes [block] inside an active Exposed transaction and asserts that exactly [expected] SQL
 * statements were executed.
 */
suspend fun <T> assertQueryCount(
    expected: Int,
    message: String? = null,
    block: suspend () -> T,
): T {
    require(expected >= 0) { "expected query count must be non-negative, was $expected" }
    val (result, executedSql) = captureExecutedSql(block)
    val prefix = message?.let { "$it: " }.orEmpty()
    assertEquals(
        expected,
        executedSql.size,
        "${prefix}Expected $expected SQL statement(s) but executed ${executedSql.size}:\n" +
            executedSql.joinToString(separator = "\n"),
    )
    return result
}

/**
 * Executes [block] inside an active Exposed transaction and asserts that at most [max] SQL
 * statements were executed.
 */
suspend fun <T> assertMaxQueryCount(
    max: Int,
    message: String? = null,
    block: suspend () -> T,
): T {
    require(max >= 0) { "max query count must be non-negative, was $max" }
    val (result, executedSql) = captureExecutedSql(block)
    val prefix = message?.let { "$it: " }.orEmpty()
    assertTrue(
        executedSql.size <= max,
        "${prefix}Expected at most $max SQL statement(s) but executed ${executedSql.size}:\n" +
            executedSql.joinToString(separator = "\n"),
    )
    return result
}

/**
 * Executes PostgreSQL `EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT)` for [sql] with bound [args] inside
 * the active Exposed transaction and returns all execution-plan lines.
 */
fun explainAnalyzeBuffers(
    sql: String,
    args: List<Pair<IColumnType<*>, Any?>> = emptyList(),
): List<String> {
    require(sql.isNotBlank()) { "SQL statement for EXPLAIN must not be blank" }
    val lines =
        TransactionManager.current().exec(
            stmt = "EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT) $sql",
            args = args,
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            buildList {
                while (resultSet.next()) {
                    add(resultSet.getString(1))
                }
            }
        }
    return lines.orEmpty()
}

private fun withRegisteredDatabase(
    dataSource: DataSource,
    block: (Database) -> Unit,
) {
    val database = DatabaseFactory.createDatabase(dataSource)
    try {
        block(database)
    } finally {
        TransactionManager.closeAndUnregister(database)
    }
}

private suspend fun seedDefaultUsers(tx: TransactionalRunner) {
    tx.transactional {
        UsersTable.insert { row ->
            row[UsersTable.email] = "test-user-1@example.com"
            row[UsersTable.name] = "Test User One"
            row[UsersTable.passwordHash] = "unused"
            row[UsersTable.role] = UserRole.BUYER
        }
        UsersTable.insert { row ->
            row[UsersTable.email] = "test-user-2@example.com"
            row[UsersTable.name] = "Test User Two"
            row[UsersTable.passwordHash] = "unused"
            row[UsersTable.role] = UserRole.BUYER
        }
    }
}
