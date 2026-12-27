/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.runWithCleanup
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private const val NO_DATA_SENTINEL = -1.0
private const val ARCHIVER_QUERY_TIMEOUT_SECONDS = 3
private const val ARCHIVER_QUERY =
    "SELECT extract(epoch FROM (now() - last_archived_time)), " +
        "extract(epoch FROM (now() - last_failed_time)) FROM pg_stat_archiver"

/**
 * Samples PostgreSQL WAL-archiver freshness on a fixed cadence and updates the data-safety gauges.
 * A failed sample leaves the previous gauge value intact and logs once per interval; the alert
 * thresholds are defined against the declared RPO in the monitoring rules, not here.
 */
class DatabaseRecoveryHealthCollector(
    private val dataSource: DataSource,
    private val metrics: DatabaseRecoveryMetrics,
    private val backgroundScope: ApplicationBackgroundScope,
    private val databaseDispatcher: CoroutineDispatcher,
    private val sampleInterval: Duration = 60.seconds,
) {
    init {
        require(sampleInterval.isFinite() && sampleInterval > Duration.ZERO) {
            "Database recovery health sample interval must be finite and positive"
        }
    }

    private var job: Job? = null

    /** Starts sampling in the shared background scope; a no-op when already running. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job =
            backgroundScope.launch(CoroutineName("database-recovery-health-collector")) {
                while (isActive) {
                    runSuspendCatching { withContext(databaseDispatcher) { sample() } }
                        .onError { failure ->
                            logger.warn {
                                "Database recovery health sample failed (${failure.javaClass.simpleName}); " +
                                    "keeping the previous gauges"
                            }
                        }
                    delay(sampleInterval)
                }
            }
    }

    /** Cancels the sampling loop; the shared background scope also cancels it on shutdown. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private fun sample() {
        val state = queryArchiverState()
        metrics.updateWalArchiveLag(state.archiveLagSeconds?.coerceAtLeast(0.0) ?: NO_DATA_SENTINEL)
        metrics.updateWalLastFailureAge(state.lastFailureAgeSeconds?.coerceAtLeast(0.0) ?: NO_DATA_SENTINEL)
    }

    private fun queryArchiverState(): WalArchiveState =
        dataSource.connection.use { connection ->
            connection.isReadOnly = true
            runWithCleanup(cleanup = { rollbackIfManualCommit(connection) }) {
                queryArchiverState(connection)
            }
        }

    private fun rollbackIfManualCommit(connection: Connection) {
        if (!connection.autoCommit) {
            connection.rollback()
        }
    }

    private fun queryArchiverState(connection: Connection): WalArchiveState =
        connection.prepareStatement(ARCHIVER_QUERY).use { statement ->
            statement.queryTimeout = ARCHIVER_QUERY_TIMEOUT_SECONDS
            statement.executeQuery().use { resultSet -> mapArchiverState(resultSet) }
        }

    private fun mapArchiverState(resultSet: ResultSet): WalArchiveState =
        if (resultSet.next()) {
            WalArchiveState(
                archiveLagSeconds = resultSet.doubleOrNull(1),
                lastFailureAgeSeconds = resultSet.doubleOrNull(2),
            )
        } else {
            WalArchiveState(archiveLagSeconds = null, lastFailureAgeSeconds = null)
        }

    private data class WalArchiveState(
        val archiveLagSeconds: Double?,
        val lastFailureAgeSeconds: Double?,
    )

    private fun ResultSet.doubleOrNull(column: Int): Double? {
        val value = getDouble(column)
        return if (wasNull()) null else value
    }
}
