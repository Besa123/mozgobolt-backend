/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.resilience.ResiliencePolicy
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import xyz.capybara.clamav.ClamavClient
import xyz.capybara.clamav.commands.scan.result.ScanResult
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeoutException

private val logger = KotlinLogging.logger {}

class ClamAvVirusScanner(
    private val config: AppConfig.ClamAv,
    private val resilience: ResiliencePolicy,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VirusScanner {
    init {
        require(config.timeoutMs in 1L..Int.MAX_VALUE.toLong()) {
            "ClamAV timeoutMs must be within 1..Int.MAX_VALUE"
        }
    }

    private val client = ClamavClient(config.host, config.port, timeoutMillis = config.timeoutMs.toInt())
    private val scanResilience = resilience.withTimeLimiter("clamAvScan", Duration.ofMillis(config.timeoutMs))

    override suspend fun scan(file: Path): VirusScanResult =
        runSuspendCatching {
            scanResilience.execute { scanInterruptibly(file) }.toVirusScanResult()
        }.getOrElse { failure ->
            if (failure !is Exception) throw failure
            if (failure is TimeoutException) {
                logger.warn(failure) { "ClamAV scan timed out after ${config.timeoutMs}ms" }
            } else {
                logger.warn(failure) { "ClamAV scan unavailable" }
            }
            VirusScanResult.Unavailable
        }

    private fun ScanResult.toVirusScanResult(): VirusScanResult =
        when (this) {
            is ScanResult.OK -> {
                VirusScanResult.Clean
            }

            is ScanResult.VirusFound -> {
                VirusScanResult.Infected(foundViruses.values.flatten().firstOrNull() ?: "unknown")
            }
        }

    private suspend fun scanInterruptibly(file: Path): ScanResult =
        runSuspendCatching {
            runInterruptible(ioDispatcher) {
                Files.newInputStream(file).buffered().use { inputStream ->
                    client.scan(inputStream)
                }
            }
        }.getOrElse { failure ->
            if (failure.hasIOExceptionCause()) throw TransientClamAvException(failure)
            throw failure
        }

    private fun Throwable.hasIOExceptionCause(): Boolean =
        generateSequence(this) { current -> current.cause }.any { cause -> cause is IOException }
}

internal class TransientClamAvException(
    cause: Throwable,
) : RuntimeException(cause)
