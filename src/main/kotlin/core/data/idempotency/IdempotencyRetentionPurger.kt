/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.PeriodicBackgroundTask
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private val logger = KotlinLogging.logger {}
private val DEFAULT_PURGE_CHECK_INTERVAL = 1.hours

class IdempotencyRetentionPurger(
    private val store: IdempotencyStore,
    backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) {
    private val task = PeriodicBackgroundTask(backgroundScope, "idempotency-retention-purger")

    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Idempotency purge check interval must be finite and positive"
        }
    }

    fun start() {
        task.startPeriodic(
            interval = checkInterval,
            runImmediately = true,
            onError = { failure ->
                logger.error(failure) {
                    "Failed to purge expired idempotency records; retrying next interval"
                }
            },
        ) { purge() }
    }

    fun stop() {
        task.stop()
    }

    suspend fun purge(): Int {
        val holdScope =
            when (val holdState = legalHoldChecker.findActiveHoldState()) {
                ActiveLegalHoldState.Global -> {
                    logger.warn {
                        "Deferring idempotency_keys retention purge because a global active legal hold exists"
                    }
                    return 0
                }

                is ActiveLegalHoldState.Scoped -> {
                    holdState.holds
                }
            }
        val excludedPrincipalScopes =
            holdScope.userIds.mapTo(mutableSetOf(), ::userPrincipalScope)
        return if (excludedPrincipalScopes.isEmpty()) {
            store.purgeExpiredRecords()
        } else {
            store.purgeExpiredRecords(excludedPrincipalScopes)
        }
    }
}
