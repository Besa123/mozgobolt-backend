/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabaseDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DatabaseRecoveryHealthCollectorTest {
    private class RecordingRecoveryMetrics : DatabaseRecoveryMetrics {
        val archiveLagUpdates = CopyOnWriteArrayList<Double>()
        val lastFailureAgeUpdates = CopyOnWriteArrayList<Double>()

        override fun updateWalArchiveLag(seconds: Double) {
            archiveLagUpdates += seconds
        }

        override fun updateWalLastFailureAge(seconds: Double) {
            lastFailureAgeUpdates += seconds
        }
    }

    @Test
    fun `constructor rejects non-positive or infinite sample interval`() {
        val metrics = RecordingRecoveryMetrics()
        val scope = ApplicationBackgroundScope()
        val ds = stubDataSource(hasRow = false)
        try {
            assertFailsWith<IllegalArgumentException> {
                DatabaseRecoveryHealthCollector(ds, metrics, scope, Dispatchers.IO, Duration.ZERO)
            }
            assertFailsWith<IllegalArgumentException> {
                DatabaseRecoveryHealthCollector(ds, metrics, scope, Dispatchers.IO, (-1).seconds)
            }
            assertFailsWith<IllegalArgumentException> {
                DatabaseRecoveryHealthCollector(ds, metrics, scope, Dispatchers.IO, Duration.INFINITE)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `samples positive, negative, null, empty, manual-commit, and failing queries safely`() =
        runBlocking {
            val rolledBack = AtomicBoolean(false)
            val metrics = RecordingRecoveryMetrics()
            val scope = ApplicationBackgroundScope()
            try {
                val ds =
                    stubDataSource(
                        hasRow = true,
                        col1 = -5.0,
                        col2 = 42.5,
                        autoCommit = false,
                        onRollback = { rolledBack.set(true) },
                    )
                val collector =
                    DatabaseRecoveryHealthCollector(
                        dataSource = ds,
                        metrics = metrics,
                        backgroundScope = scope,
                        databaseDispatcher = Dispatchers.IO,
                        sampleInterval = 500.milliseconds,
                    )
                collector.start()
                collector.start() // idempotent
                waitUntil { metrics.archiveLagUpdates.isNotEmpty() }
                collector.stop()

                assertEquals(0.0, metrics.archiveLagUpdates.first())
                assertEquals(42.5, metrics.lastFailureAgeUpdates.first())
                assertTrue(rolledBack.get(), "manual-commit connection must roll back read-only sample")
            } finally {
                scope.cancelAndJoin()
            }

            // Null column values -> sentinel -1.0
            val nullMetrics = RecordingRecoveryMetrics()
            val nullScope = ApplicationBackgroundScope()
            try {
                val collector =
                    DatabaseRecoveryHealthCollector(
                        dataSource = stubDataSource(hasRow = true, col1 = null, col2 = null),
                        metrics = nullMetrics,
                        backgroundScope = nullScope,
                        databaseDispatcher = Dispatchers.IO,
                        sampleInterval = 500.milliseconds,
                    )
                collector.start()
                waitUntil { nullMetrics.archiveLagUpdates.isNotEmpty() }
                collector.stop()
                assertEquals(-1.0, nullMetrics.archiveLagUpdates.first())
                assertEquals(-1.0, nullMetrics.lastFailureAgeUpdates.first())
            } finally {
                nullScope.cancelAndJoin()
            }

            // Empty result set -> sentinel -1.0
            val emptyMetrics = RecordingRecoveryMetrics()
            val emptyScope = ApplicationBackgroundScope()
            try {
                val collector =
                    DatabaseRecoveryHealthCollector(
                        dataSource = stubDataSource(hasRow = false),
                        metrics = emptyMetrics,
                        backgroundScope = emptyScope,
                        databaseDispatcher = Dispatchers.IO,
                        sampleInterval = 500.milliseconds,
                    )
                collector.start()
                waitUntil { emptyMetrics.archiveLagUpdates.isNotEmpty() }
                collector.stop()
                assertEquals(-1.0, emptyMetrics.archiveLagUpdates.first())
                assertEquals(-1.0, emptyMetrics.lastFailureAgeUpdates.first())
            } finally {
                emptyScope.cancelAndJoin()
            }

            // Failing query preserves previous gauges without crashing
            val failingMetrics = RecordingRecoveryMetrics()
            val failingScope = ApplicationBackgroundScope()
            try {
                val collector =
                    DatabaseRecoveryHealthCollector(
                        dataSource = stubDataSource(throwOnConnect = true),
                        metrics = failingMetrics,
                        backgroundScope = failingScope,
                        databaseDispatcher = Dispatchers.IO,
                        sampleInterval = 30.milliseconds,
                    )
                collector.start()
                delay(80.milliseconds)
                collector.stop()
                assertTrue(failingMetrics.archiveLagUpdates.isEmpty())
            } finally {
                failingScope.cancelAndJoin()
            }
        }

    @Test
    fun `samples pg_stat_archiver against real PostgreSQL 18`() {
        skipIfNoDocker()
        withRealDatabaseDataSource { _, _, dataSource ->
            val metrics = RecordingRecoveryMetrics()
            val scope = ApplicationBackgroundScope()
            try {
                val collector =
                    DatabaseRecoveryHealthCollector(
                        dataSource = dataSource,
                        metrics = metrics,
                        backgroundScope = scope,
                        databaseDispatcher = Dispatchers.IO,
                        sampleInterval = 500.milliseconds,
                    )
                collector.start()
                waitUntil { metrics.archiveLagUpdates.isNotEmpty() }
                collector.stop()
                assertEquals(-1.0, metrics.archiveLagUpdates.first())
                assertEquals(-1.0, metrics.lastFailureAgeUpdates.first())
            } finally {
                scope.cancelAndJoin()
            }
        }
    }

    private suspend fun waitUntil(predicate: () -> Boolean) {
        repeat(50) {
            if (predicate()) return
            delay(20.milliseconds)
        }
        assertTrue(predicate(), "Timed out waiting for collector sample")
    }

    private fun stubDataSource(
        hasRow: Boolean = true,
        col1: Double? = null,
        col2: Double? = null,
        autoCommit: Boolean = true,
        throwOnConnect: Boolean = false,
        onRollback: () -> Unit = {},
    ): DataSource {
        val resultSet = stubResultSet(hasRow, col1, col2)
        val statement = stubPreparedStatement(resultSet)
        val connection = stubConnection(statement, autoCommit, onRollback)
        return Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
        ) { _, method, _ ->
            if (method.name == "getConnection") {
                if (throwOnConnect) throw SQLException("simulated outage")
                connection
            } else {
                null
            }
        } as DataSource
    }

    private fun stubResultSet(
        hasRow: Boolean,
        col1: Double?,
        col2: Double?,
    ): ResultSet {
        var lastWasNull = false
        return Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
        ) { _, method, args ->
            when (method.name) {
                "next" -> {
                    hasRow
                }

                "getDouble" -> {
                    val value = if (args?.firstOrNull() as? Int == 1) col1 else col2
                    lastWasNull = value == null
                    value ?: 0.0
                }

                "wasNull" -> {
                    lastWasNull
                }

                "close" -> {
                    null
                }

                else -> {
                    null
                }
            }
        } as ResultSet
    }

    private fun stubPreparedStatement(resultSet: ResultSet): PreparedStatement =
        Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "executeQuery" -> resultSet
                "setQueryTimeout", "close" -> Unit
                else -> null
            }
        } as PreparedStatement

    private fun stubConnection(
        statement: PreparedStatement,
        autoCommit: Boolean,
        onRollback: () -> Unit,
    ): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "prepareStatement" -> statement
                "getAutoCommit" -> autoCommit
                "rollback" -> onRollback()
                "setReadOnly", "close" -> Unit
                else -> null
            }
        } as Connection
}
