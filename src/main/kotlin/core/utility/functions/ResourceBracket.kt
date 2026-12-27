/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

private const val POSITIVE_TIMEOUT_MESSAGE = "Cleanup timeout must be positive"

/**
 * Runs [block] and unconditionally executes [cleanup] on normal exit, exception, or cancellation
 * (Haskell `Control.Exception.finally`). If both [block] and [cleanup] throw, [cleanup]'s failure
 * is attached as suppressed so the primary cause (including cancellation or fatal errors) is never
 * masked.
 */
@Suppress("TooGenericExceptionCaught")
inline fun <T> runWithCleanup(
    cleanup: () -> Unit,
    block: () -> T,
): T {
    var primaryFailure: Throwable? = null
    try {
        return block()
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        executeSyncCleanup(primaryFailure, cleanup)
    }
}

/**
 * Runs [block] and, only when [block] fails with an exception, fatal error, or cancellation,
 * executes [onFailure] before rethrowing the original failure (Haskell `Control.Exception.onException`).
 * Any exception thrown by [onFailure] is attached as suppressed so the primary cause is never masked.
 */
@Suppress("TooGenericExceptionCaught")
inline fun <T> runWithFailureCleanup(
    onFailure: () -> Unit,
    block: () -> T,
): T =
    try {
        block()
    } catch (failure: Throwable) {
        executeSyncCleanup(failure, onFailure)
        throw failure
    }

/**
 * Acquires a resource via [acquire], runs [use] with it, and unconditionally passes it to [release]
 * on normal exit, exception, or cancellation (Haskell `Control.Exception.bracket`). If [acquire]
 * throws, [release] is not called. Secondary release failures are attached as suppressed when [use]
 * already failed.
 */
inline fun <R, T> bracket(
    acquire: () -> R,
    release: (R) -> Unit,
    use: (R) -> T,
): T {
    val resource = acquire()
    return runWithCleanup(cleanup = { release(resource) }) {
        use(resource)
    }
}

/**
 * Runs [block] with this sensitive [ByteArray] and unconditionally zeroes all bytes on exit
 * (normal return, exception, or cancellation).
 */
inline fun <T> ByteArray.useAndZero(block: (ByteArray) -> T): T =
    runWithCleanup(cleanup = { fill(0) }) {
        block(this)
    }

/**
 * Executes [cleanup] under [NonCancellable] bounded by [timeout] so teardown cannot hang
 * indefinitely or throw `TimeoutCancellationException` out of a `finally` block. Invokes
 * [onTimeout] if [cleanup] does not finish within [timeout].
 */
suspend fun runNonCancellableCleanup(
    timeout: Duration,
    onTimeout: () -> Unit = {},
    cleanup: suspend () -> Unit,
) {
    require(timeout > Duration.ZERO) { POSITIVE_TIMEOUT_MESSAGE }
    withContext(NonCancellable) {
        val completed = withTimeoutOrNull(timeout) { cleanup() }
        if (completed == null) {
            onTimeout()
        }
    }
}

/**
 * Runs [block] and unconditionally executes [cleanup] under [NonCancellable] bounded by
 * [cleanupTimeout] on normal exit, exception, or cancellation (Haskell `Control.Exception.finally`
 * for suspending teardown). If both [block] and [cleanup] throw, [cleanup]'s failure is attached as
 * suppressed so the primary cause is never masked.
 */
@Suppress("TooGenericExceptionCaught")
suspend fun <T> runSuspendWithCleanup(
    cleanupTimeout: Duration,
    onCleanupTimeout: () -> Unit = {},
    cleanup: suspend () -> Unit,
    block: suspend () -> T,
): T {
    require(cleanupTimeout > Duration.ZERO) { POSITIVE_TIMEOUT_MESSAGE }
    var primaryFailure: Throwable? = null
    try {
        currentCoroutineContext().ensureActive()
        val value = block()
        currentCoroutineContext().ensureActive()
        return value
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        executeSuspendCleanup(
            primaryFailure = primaryFailure,
            cleanupTimeout = cleanupTimeout,
            onCleanupTimeout = onCleanupTimeout,
            cleanup = cleanup,
        )
    }
}

/**
 * Acquires a resource via [acquire], runs [use] with it, and unconditionally passes it to [release]
 * under [NonCancellable] bounded by [cleanupTimeout] on normal exit, exception, or cancellation
 * (Haskell `Control.Exception.bracket` for suspending resources). If [acquire] throws, [release] is
 * not called.
 */
suspend fun <R, T> bracketSuspend(
    acquire: suspend () -> R,
    release: suspend (R) -> Unit,
    cleanupTimeout: Duration,
    onCleanupTimeout: () -> Unit = {},
    use: suspend (R) -> T,
): T {
    require(cleanupTimeout > Duration.ZERO) { POSITIVE_TIMEOUT_MESSAGE }
    currentCoroutineContext().ensureActive()
    val resource = acquire()
    return runSuspendWithCleanup(
        cleanupTimeout = cleanupTimeout,
        onCleanupTimeout = onCleanupTimeout,
        cleanup = { release(resource) },
    ) {
        use(resource)
    }
}

/**
 * Runs [block] and, if [block] fails with any exception, fatal error, or coroutine cancellation
 * (including caller cancellation), executes [onFailureOrCancellation] under [NonCancellable]
 * bounded by [cleanupTimeout] before rethrowing the original failure. Any exception thrown by
 * [onFailureOrCancellation] is attached as suppressed so the primary cause is never masked.
 */
@Suppress("TooGenericExceptionCaught")
suspend fun <T> runSuspendWithFailureCleanup(
    cleanupTimeout: Duration,
    onCleanupTimeout: () -> Unit = {},
    onFailureOrCancellation: suspend () -> Unit,
    block: suspend () -> T,
): T {
    require(cleanupTimeout > Duration.ZERO) { POSITIVE_TIMEOUT_MESSAGE }
    try {
        currentCoroutineContext().ensureActive()
        val value = block()
        currentCoroutineContext().ensureActive()
        return value
    } catch (failure: Throwable) {
        executeSuspendCleanup(
            primaryFailure = failure,
            cleanupTimeout = cleanupTimeout,
            onCleanupTimeout = onCleanupTimeout,
            cleanup = onFailureOrCancellation,
        )
        throw failure
    }
}

@PublishedApi
@Suppress("TooGenericExceptionCaught")
internal inline fun executeSyncCleanup(
    primaryFailure: Throwable?,
    cleanup: () -> Unit,
) {
    if (primaryFailure == null) {
        cleanup()
        return
    }
    try {
        cleanup()
    } catch (cleanupFailure: Throwable) {
        primaryFailure.addSuppressedIfDistinct(cleanupFailure)
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun executeSuspendCleanup(
    primaryFailure: Throwable?,
    cleanupTimeout: Duration,
    onCleanupTimeout: () -> Unit,
    cleanup: suspend () -> Unit,
) {
    if (primaryFailure == null) {
        runNonCancellableCleanup(
            timeout = cleanupTimeout,
            onTimeout = onCleanupTimeout,
            cleanup = cleanup,
        )
        return
    }
    try {
        runNonCancellableCleanup(
            timeout = cleanupTimeout,
            onTimeout = onCleanupTimeout,
            cleanup = cleanup,
        )
    } catch (cleanupFailure: Throwable) {
        primaryFailure.addSuppressedIfDistinct(cleanupFailure)
    }
}
