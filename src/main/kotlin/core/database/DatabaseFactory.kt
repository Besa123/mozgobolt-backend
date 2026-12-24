/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeCapacityConfig
import com.mozgobolt.core.modules.effectiveDirectUrl
import com.mozgobolt.core.modules.effectiveMigrationPassword
import com.mozgobolt.core.modules.effectiveMigrationUser
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.jdbc.Database
import java.sql.Connection
import javax.sql.DataSource
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** Creates PostgreSQL connection pools, Exposed database handles, and Flyway migrations. */
object DatabaseFactory {
    private const val MIN_IDLE_CONNECTIONS = 2
    private const val MILLIS_PER_SECOND = 1_000
    private const val SOCKET_TIMEOUT_HEADROOM_SECONDS = 10
    private const val MIN_SOCKET_TIMEOUT_SECONDS = 20
    private const val CONNECT_TIMEOUT_SECONDS = "5"
    private const val CANCEL_SIGNAL_TIMEOUT_SECONDS = "5"
    private const val DEFAULT_APPLICATION_NAME = "mozgobolt-api"
    private const val DEFAULT_POOL_NAME = "MozgoBolt-Pool"
    private const val FLYWAY_APPLICATION_NAME = "mozgobolt-flyway"
    private const val FLYWAY_POOL_NAME = "MozgoBolt-Flyway-Pool"
    private const val MAINTENANCE_APPLICATION_NAME = "mozgobolt-maintenance"
    private const val MAINTENANCE_POOL_NAME = "MozgoBolt-Maintenance-Pool"
    private const val MAINTENANCE_POOL_SIZE = 2
    private const val MAINTENANCE_STATEMENT_TIMEOUT_MS = 60_000
    private const val DEFAULT_MAX_ATTEMPTS = 1
    private const val DEFAULT_QUERY_TIMEOUT_SECONDS = 15
    private const val WARN_LONG_QUERIES_DURATION_MS = 500L
    private const val LOG_TOO_MUCH_RESULT_SETS_THRESHOLD = 20
    private const val LEAK_DETECTION_HEADROOM_MS = 10_000L
    private const val MIN_LEAK_DETECTION_MS = 45_000L
    private val CONNECTION_TIMEOUT = 10.seconds
    private val VALIDATION_TIMEOUT = 5.seconds
    private val IDLE_TIMEOUT = 10.minutes
    private val MAX_LIFETIME = 30.minutes
    private val KEEPALIVE_TIME = 5.minutes

    fun createHikariDataSource(
        dbUrl: String,
        dbUser: String,
        dbPassword: String,
        poolSize: Int = RuntimeCapacityConfig.DEFAULT_DATABASE_POOL_SIZE,
    ): DataSource =
        createHikariDataSource(
            config = AppConfig.Database(url = dbUrl, user = dbUser, password = dbPassword),
            poolSize = poolSize,
        )

    fun createHikariDataSource(
        config: AppConfig.Database,
        poolSize: Int = RuntimeCapacityConfig.DEFAULT_DATABASE_POOL_SIZE,
        applicationName: String = DEFAULT_APPLICATION_NAME,
        poolName: String = DEFAULT_POOL_NAME,
    ): HikariDataSource {
        require(poolSize > 0) { "Database pool size must be greater than zero" }
        require(poolName.isNotBlank()) { "Database poolName must not be blank" }
        require(config.statementTimeoutMs > 0) { "Database statementTimeoutMs must be greater than zero" }
        require(config.lockTimeoutMs > 0) { "Database lockTimeoutMs must be greater than zero" }
        require(config.idleInTransactionTimeoutMs > 0) {
            "Database idleInTransactionTimeoutMs must be greater than zero"
        }
        require(config.transactionTimeoutMs > 0) { "Database transactionTimeoutMs must be greater than zero" }

        val configuredMinimumIdle = minOf(MIN_IDLE_CONNECTIONS, poolSize)
        val configuredPoolName = poolName
        val configuredLeakDetectionThresholdMs =
            maxOf(config.transactionTimeoutMs.toLong() + LEAK_DETECTION_HEADROOM_MS, MIN_LEAK_DETECTION_MS)
        val socketTimeoutSeconds =
            ((config.statementTimeoutMs / MILLIS_PER_SECOND) + SOCKET_TIMEOUT_HEADROOM_SECONDS)
                .coerceAtLeast(MIN_SOCKET_TIMEOUT_SECONDS)

        val hikariConfig =
            HikariConfig().apply {
                driverClassName = "org.postgresql.Driver"
                jdbcUrl = config.url
                username = config.user
                password = config.password
                this.poolName = configuredPoolName
                maximumPoolSize = poolSize
                minimumIdle = configuredMinimumIdle
                isAutoCommit = false
                transactionIsolation = "TRANSACTION_READ_COMMITTED"
                connectionTimeout = CONNECTION_TIMEOUT.inWholeMilliseconds
                validationTimeout = VALIDATION_TIMEOUT.inWholeMilliseconds
                idleTimeout = IDLE_TIMEOUT.inWholeMilliseconds
                maxLifetime = MAX_LIFETIME.inWholeMilliseconds
                keepaliveTime = KEEPALIVE_TIME.inWholeMilliseconds
                leakDetectionThreshold = configuredLeakDetectionThresholdMs
                addDataSourceProperty("ApplicationName", applicationName)
                addDataSourceProperty("reWriteBatchedInserts", "true")
                addDataSourceProperty("autosave", "never")
                addDataSourceProperty("tcpKeepAlive", "true")
                addDataSourceProperty("connectTimeout", CONNECT_TIMEOUT_SECONDS)
                addDataSourceProperty("cancelSignalTimeout", CANCEL_SIGNAL_TIMEOUT_SECONDS)
                addDataSourceProperty("socketTimeout", socketTimeoutSeconds.toString())
            }

        return HikariDataSource(hikariConfig).also {
            logger.info { "Database pool started (max=$poolSize, minIdle=$configuredMinimumIdle)" }
        }
    }

    fun createDatabase(
        dataSource: DataSource,
        queryTimeoutSeconds: Int = DEFAULT_QUERY_TIMEOUT_SECONDS,
    ): Database {
        require(queryTimeoutSeconds > 0) { "Database queryTimeoutSeconds must be greater than zero" }
        return Database
            .connect(
                datasource = dataSource,
                databaseConfig =
                    DatabaseConfig {
                        defaultMaxAttempts = DEFAULT_MAX_ATTEMPTS
                        defaultQueryTimeout = queryTimeoutSeconds
                        defaultIsolationLevel = Connection.TRANSACTION_READ_COMMITTED
                        useNestedTransactions = false
                        keepLoadedReferencesOutOfTransaction = false
                        warnLongQueriesDuration = WARN_LONG_QUERIES_DURATION_MS
                        logTooMuchResultSetsThreshold = LOG_TOO_MUCH_RESULT_SETS_THRESHOLD
                    },
            )
            .also {
                logger.info { "Exposed ORM connected to database" }
            }
    }

    fun runFlywayMigration(database: DataSource) {
        val flyway =
            Flyway
                .configure()
                .dataSource(database)
                .locations("classpath:db/migration")
                .initSql("SET lock_timeout = '5s'; SET statement_timeout = '60s'; COMMIT")
                .validateOnMigrate(true)
                .load()

        val result = flyway.migrate()
        logger.info { "Flyway migration complete: ${result.migrationsExecuted} migrations applied" }
    }

    fun runFlywayMigration(config: AppConfig.Database) {
        createHikariDataSource(
            config = config.toMaintenanceDatabaseConfig(),
            poolSize = MAINTENANCE_POOL_SIZE,
            applicationName = FLYWAY_APPLICATION_NAME,
            poolName = FLYWAY_POOL_NAME,
        ).use { dataSource ->
            runFlywayMigration(dataSource)
        }
    }

    /** Creates a small direct-URL pool using migration credentials for out-of-band DDL maintenance. */
    fun createMaintenanceDataSource(config: AppConfig.Database): HikariDataSource =
        createHikariDataSource(
            config = config.toMaintenanceDatabaseConfig(),
            poolSize = MAINTENANCE_POOL_SIZE,
            applicationName = MAINTENANCE_APPLICATION_NAME,
            poolName = MAINTENANCE_POOL_NAME,
        )

    private fun AppConfig.Database.toMaintenanceDatabaseConfig(): AppConfig.Database =
        copy(
            url = effectiveDirectUrl(),
            user = effectiveMigrationUser(),
            password = effectiveMigrationPassword(),
            statementTimeoutMs = maxOf(statementTimeoutMs, MAINTENANCE_STATEMENT_TIMEOUT_MS),
            idleInTransactionTimeoutMs = maxOf(idleInTransactionTimeoutMs, MAINTENANCE_STATEMENT_TIMEOUT_MS),
            transactionTimeoutMs = maxOf(transactionTimeoutMs, MAINTENANCE_STATEMENT_TIMEOUT_MS),
        )
}
