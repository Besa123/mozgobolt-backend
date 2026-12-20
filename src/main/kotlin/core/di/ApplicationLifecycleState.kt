/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** Attribute key storing the process-wide [ApplicationLifecycleState] for probes and SSE drain. */
val APP_LIFECYCLE_ATTRIBUTE = AttributeKey<ApplicationLifecycleState>("app-lifecycle-state")

/**
 * Tracks startup completion and graceful shutdown draining so `/startup`, `/ready`, and long-lived
 * SSE streams react deterministically to boot and `SIGTERM` without relying on dependency timeouts.
 */
class ApplicationLifecycleState {
    private val startedFlag = AtomicBoolean(false)
    private val drainingState = MutableStateFlow(false)

    val isStarted: Boolean
        get() = startedFlag.get()

    val isDraining: Boolean
        get() = drainingState.value

    val drainingFlow: StateFlow<Boolean> = drainingState.asStateFlow()

    fun markStarted() {
        startedFlag.set(true)
    }

    fun markDraining() {
        drainingState.value = true
    }
}
