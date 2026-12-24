/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import io.ktor.server.application.Application
import java.util.Locale

/**
 * Runtime deployment environment classifier with fail-closed hardening defaults.
 */
enum class AppEnvironment {
    /** Local developer workstation environment. */
    LOCAL,

    /** Automated test suite environment. */
    TEST,

    /** Pre-production staging environment; requires full production hardening. */
    STAGING,

    /** Live production environment; requires full production hardening. */
    PRODUCTION,

    /** Missing, blank, or unrecognized environment string; fails closed to production hardening. */
    UNKNOWN,
    ;

    /** `true` only for [LOCAL] and [TEST] environments. */
    val isLocalOrTest: Boolean
        get() = this == LOCAL || this == TEST

    /** `true` for [STAGING], [PRODUCTION], and [UNKNOWN] so misconfiguration fails closed. */
    val isProductionHardened: Boolean
        get() = !isLocalOrTest

    /** Parser for raw environment configuration strings. */
    companion object {
        /** Parses [raw] into an [AppEnvironment], mapping unrecognized values to [UNKNOWN]. */
        fun from(raw: String?): AppEnvironment =
            when (raw?.run { trim().lowercase(Locale.ROOT) }) {
                "local", "dev", "development" -> LOCAL
                "test" -> TEST
                "staging" -> STAGING
                "production", "prod" -> PRODUCTION
                else -> UNKNOWN
            }
    }
}

/** Reads `ktor.environment` for this [Application], defaulting to [AppEnvironment.UNKNOWN] if absent. */
fun Application.appEnvironment(): AppEnvironment =
    AppEnvironment.from(environment.config.propertyOrNull("ktor.environment")?.getString())
