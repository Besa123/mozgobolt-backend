/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

private const val PRODUCTION_ENVIRONMENT = "production"

/** Returns [configured] when set; production requires it, other environments use [fallback]. */
internal fun secretOrFallback(
    configured: String,
    envName: String,
    runtimeEnvironment: String,
    fallback: () -> String,
): String =
    configured.takeIf(String::isNotBlank)
        ?: if (runtimeEnvironment == PRODUCTION_ENVIRONMENT) {
            error("$envName must be configured in production")
        } else {
            fallback()
        }
