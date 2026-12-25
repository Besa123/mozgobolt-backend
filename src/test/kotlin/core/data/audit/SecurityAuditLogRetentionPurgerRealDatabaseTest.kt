/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.domain.audit.SecurityAuditLogPartitionManager
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabaseDataSource
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SecurityAuditLogRetentionPurgerRealDatabaseTest {
    @Test
    fun `constructor rejects invalid intervals and start handles partition errors gracefully`() =
        runBlocking {
            val failingManager =
                object : SecurityAuditLogPartitionManager {
                    val ensureCalls = AtomicInteger(0)

                    override suspend fun ensurePartitions(anchor: Instant?): Int {
                        ensureCalls.incrementAndGet()
                        error("simulated partition DDL error")
                    }

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> = emptyList()
                }
            val scope = ApplicationBackgroundScope()
            try {
                assertFailsWith<IllegalArgumentException> {
                    SecurityAuditLogRetentionPurger(
                        failingManager,
                        NoopTransactionalRunner(),
                        scope,
                        checkInterval = Duration.ZERO,
                    )
                }
                assertFailsWith<IllegalArgumentException> {
                    SecurityAuditLogRetentionPurger(
                        failingManager,
                        NoopTransactionalRunner(),
                        scope,
                        retentionPeriod = (-1).seconds,
                    )
                }

                val purger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = failingManager,
                        tx = NoopTransactionalRunner(),
                        backgroundScope = scope,
                        checkInterval = 30.milliseconds,
                        retentionPeriod = 30.days,
                    )
                purger.start()
                purger.start() // idempotent
                repeat(40) {
                    if (failingManager.ensureCalls.get() >= 2) return@repeat
                    delay(20.milliseconds)
                }
                purger.stop()
                assertTrue(failingManager.ensureCalls.get() >= 2)
            } finally {
                scope.cancelAndJoin()
            }
        }

    @Test
    fun `ensures and purges security_audit_log partitions against real PostgreSQL 18`() {
        skipIfNoDocker()
        withRealDatabaseDataSource { _, tx, dataSource ->
            val manager = PostgresSecurityAuditLogPartitionManager(dataSource, Dispatchers.IO)
            val scope = ApplicationBackgroundScope()
            try {
                val purger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = manager,
                        tx = tx,
                        backgroundScope = scope,
                        checkInterval = 500.milliseconds,
                        retentionPeriod = 365.days,
                    )

                // Routine ensurePartitions + anchored historical partition creation.
                assertTrue(purger.ensurePartitions() >= 0)
                val historicalAnchor = Instant.parse("2020-01-15T00:00:00Z")
                assertTrue(manager.ensurePartitions(historicalAnchor) >= 1)

                // Purge drops the expired 2020-01 monthly partition.
                val dropped = purger.purge()
                assertTrue(
                    dropped.any { name -> "202001" in name },
                    "Expected 202001 partition to be dropped: $dropped",
                )

                // Start/stop loop executes cleanly against real DB.
                purger.start()
                delay(50.milliseconds)
                purger.stop()
            } finally {
                scope.cancelAndJoin()
            }
        }
    }
}
