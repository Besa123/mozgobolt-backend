/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.audit.SecurityAuditLogPartitionManager
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_AUDIT_PARTITION_CHECK_INTERVAL = 24.hours
internal const val DEFAULT_SECURITY_AUDIT_LOG_RETENTION_DAYS = 365

/**
 * Maintains monthly `security_audit_log` partitions: pre-creates upcoming monthly partitions and
 * detaches/drops partitions whose upper bound is past [retentionPeriod] (default 365 days).
 */
class SecurityAuditLogRetentionPurger(
    private val partitionManager: SecurityAuditLogPartitionManager,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_AUDIT_PARTITION_CHECK_INTERVAL,
    private val retentionPeriod: Duration = DEFAULT_SECURITY_AUDIT_LOG_RETENTION_DAYS.days,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
    private val nowProvider: () -> Instant = PostgresDatabaseClock::now,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Security audit log purge interval must be finite and positive"
        }
        require(retentionPeriod.isFinite() && retentionPeriod > Duration.ZERO) {
            "Security audit log retention period must be finite and positive"
        }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("security-audit-log-retention-purger")) {
                ensurePartitionsSafely()
                while (isActive) {
                    delay(checkInterval)
                    ensurePartitionsSafely()
                    runSuspendCatching { purge() }
                        .onError { failure ->
                            logger.error(failure) {
                                "Failed to drop expired security_audit_log partitions; retrying next interval"
                            }
                        }
                }
            }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun ensurePartitions(): Int = partitionManager.ensurePartitions()

    suspend fun purge(): List<String> {
        val (holdState, databaseNow) =
            tx.transactional {
                val state = legalHoldChecker.findActiveHoldState()
                val now = if (state is ActiveLegalHoldState.Scoped) nowProvider() else Instant.EPOCH
                state to now
            }
        val holdScope =
            when (holdState) {
                ActiveLegalHoldState.Global -> {
                    logger.warn {
                        "Deferring security_audit_log expired partition drop because a global active legal hold exists"
                    }
                    return emptyList()
                }

                is ActiveLegalHoldState.Scoped -> {
                    holdState.holds
                }
            }
        val cutoff = databaseNow.minus(retentionPeriod.toJavaDuration())
        return if (holdScope.isEmpty) {
            partitionManager.dropExpiredPartitions(cutoff)
        } else {
            partitionManager.dropExpiredPartitions(cutoff, holdScope)
        }
    }

    private suspend fun ensurePartitionsSafely() {
        runSuspendCatching { ensurePartitions() }
            .onError { failure ->
                logger.error(failure) {
                    "Failed to ensure security_audit_log partitions; retrying next interval"
                }
            }
    }
}
